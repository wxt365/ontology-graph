# 单机性能验收

测试分为持续混合负载和规模/并发采样。两组串行执行，使用已有 Doris，各自创建随机库和独立服务，结束后删除本轮测试库。不会停止或重启 FE/BE。持续负载的具体判定见[持续负载方案](sustained-load-acceptance.md)，FE 故障和跨主机验收仍需相应环境。

## 准备环境

需要 Java 21、Maven、Python 3，先在仓库根目录执行 `mvn package`，构建含工作台的最终 JAR。设置 `JAVA_HOME`、Doris 根连接 `DORIS_TEST_URL`、`GRAPH_USER`、`GRAPH_PASSWORD`。使用有权限创建、写入和删除随机测试库的账号。数据库密码通过环境传入，不放进命令参数或报告。

```sh
GRAPH_SOAK_TESTS=true GRAPH_SOAK_SECONDS=600 GRAPH_SOAK_CLIENTS=8 \
  mvn -Dtest=SustainedLoadTest test

GRAPH_PERFORMANCE_TESTS=true python3 tools/doris_performance.py \
  --output target/performance/scaled-100k \
  --nodes 100000 --fanout 10 --seconds 10 --concurrency 1 4 8 16
```

第二条命令的输出目录必须尚不存在，保留报告和服务日志。macOS 可在命令前加 `caffeinate -i`，仅在运行期间防止空闲休眠。两组执行期间不要重新打包或执行 `mvn clean`。

## 规模和查询

`doris_performance.py` 以 `DorisPerformanceData.java` 准备数据。默认有 100,000 个人员顶点、1,000,000 条出度为 10 的 links 边，以及 100,000 条形成环的 next 边。每个顶点及每条边的身份唯一。顶点按 id 使用 UNIQUE KEY，边表按 src/id 排序、按 src 分桶，dst 使用 Bloom Filter，均为 4 桶、单副本。布局适合本轮出向邻接访问，不能直接推广到任意源表布局。

| 查询 | 预期结果 | 执行方式 |
| --- | --- | --- |
| 单点 id 查询 | 对应 id 和名称 | SQL |
| 一跳 links | 按 id 排序的 10 个相邻顶点 | SQL |
| 两跳 links 计数 | 100 条匹配路径 | SQL |
| 五跳 next | 起点 id 加 5 的顶点 | 身份键锚定的单SQL |
| next 的 1～5 跳变长路径 | 后续 5 个顶点 | Frontier |
| next 的五跳最短路径 | 距离 5 | BFS |

种子在 0～31 间轮换，避开环边界。每种查询先预热 8 次，再分别按指定并发数连续采样。成功响应必须版本为 1、无结果截断、行集与独立算术预期完全一致。错误结果、超时、连接错误和未知错误会使本轮失败。只有 `503 QUERY_BUSY` 单独计为预期容量拒绝，不算成功吞吐。

JDBC 对照使用 24 个种子，前 8 次预热、后 16 次统计，逐次校验数据。仅覆盖单点、一跳、两跳计数和五跳连接。它是手写 SQL 的单连接参考，可能与引擎 SQL 的连接结构不同。报告不把两者的差值直接归因于协议或编译开销。变长和 BFS 不使用依赖数据规律的捷径 SQL 充当性能对照。

## 报告与判定

`report.json` 保存最终 JAR 指纹、Doris FE/BE 版本、实际表行数、配置、每个场景的成功吞吐与 P50/P95/P99、所有请求的 P95、按原因分类的成功/繁忙/失败计数，以及资源时间序列。延迟使用实际样本的最近秩百分位。吞吐分母包括采样启动和收尾开销，是闭环客户端在该场景中的实测速率。

资源每约一秒采样，包含 JVM 堆、JMX 可见直接缓冲、进程 RSS、CPU 时间、线程、文件描述符、活动查询和连接池。缺失指标保留 null。CPU 时间以该版本 Micrometer 发布的纳秒累计计数换算为秒。服务额外保留 GC 日志。计时负载结束后，每个场景另执行一次带执行标识的查询，记录其实际执行方式、SQL 调用数和分阶段耗时。这些诊断请求不计入吞吐和延迟样本，Doris Profile 未采集时保持未知。负载结束后活动查询、借出连接和等待连接必须归零，并检查异常日志及连接池优雅关闭。

`PASS` 表示本轮结果正确、没有非预期错误且资源完成回收。不同并发度下的繁忙比例单独评估，不能以拒绝请求的快速返回提高成功吞吐结论。当前工具不设统一业务延迟目标，需按部署环境确定。

## 关联源端 Profile

源端诊断与吞吐采样分别执行。需要评估实际算子时，仅对本轮自己的测试会话启用`enable_profile=true`和`profile_level=2`；如临时关闭该会话的`enable_sql_cache`，须记录该差异，常规容量保持默认策略。关闭SQL结果缓存也不等于清空Doris数据缓存。

完整消费并关闭业务查询的结果集后，立即在同一连接执行`SELECT last_query_id()`，在插入其他SQL之前保存该ID，再通过`GET /api/profile/text?query_id=<本轮查询ID>`读取指定Profile。需同时检查HTTP状态和接口业务状态，不能据HTTP 200误判成功，也不通过遍历共享查询列表猜测关联。Profile中须核对QueryId、测试库、SQL/绑定、任务状态及缓存状态，避免关联到诊断控制SQL。

为取ID增加的SQL、Profile采集和接口等待不计入容量数据。记录中区分Profile源端相对耗时、客户端耗时、JDBC读取行数和具体源端计数器；不同层次的MergedProfile/DetailProfile及PerScanner计数不能重复累加。Profile缺失时保持未知，不以执行摘要或JDBC行数替代。原锚定五跳的关闭证据和非身份属性定位成本见[PERF-001](../project/known-issues.md#perf-001深固定路径的执行成本待优化)。

## 逐SQL累计耗时排查

优先使用已有执行摘要的`statements`，按`sequence/layer`核对已结束尝试的JDBC耗时、实际读取行数、JDBC期限、执行标记和失败类别，逐项区分种子、邻接与层外整理。`elapsedMs`包括prepare、绑定、读取和资源关闭，不能直接等同Doris执行时间；逐条时间是查询execute阶段的子项。失败层、总期限与单条失败分别解释，某条SQL成功不表示整次图查询已在总期限内完成。上限、省略、前置SQL及未知字段口径见[单次执行摘要](../usage/query-execution-summary.md#逐条sql与源端关联)。

需要源端精确关联时，仅在本轮专用服务中显式配置`graph.diagnostics.sql-correlation-enabled=true`，按原UUID预留/执行并读取摘要。以`/*ontograph:{requestId}:{sequence}*/`匹配对应测试库的既有Doris审计，从中取得真实QueryId、时间和源端计数器；只核对`executed=true`且`sourceCorrelated=true`的尝试。不遍历共享查询列表猜测、不额外发送取ID SQL，也不把源端审计缺失当作0。保留每条关联是否唯一、未匹配项及日志采集范围。开启注释可能改变源端缓存键，相关请求单独标为诊断，不与常规容量样本合并。

辅助摘要回读失败不得掩盖原业务HTTP错误；认领前拒绝仍为RESERVED时只说明未执行，不能强造终态。定位引擎耗时时可将诊断业务和摘要直连原执行节点以隔离转发影响，但明确该路由差异，不作为统一入口容量通过。

先串行验证预期结果、明细与审计关联，再按需要在原查询/连接/准入预算下采集失败现场；不增加业务RUN自动重试，不提高预算或放宽繁忙保护线。串行复验成功只证明查询与采集链路可用，不能据此关闭并发超时根因。结束后分别核对活跃资源、随机库清理及共享服务未被本轮重启；原FAIL与后续PASS独立保留。

## 结果适用范围

此工具仅测 REST。Bolt 的驱动、部分消费、RESET、断连和连接轮换由持续混合负载覆盖。较小规模的检查只能验证工具及功能，不能推断大规模性能。需要比较规模变化时，以不同输出目录重复执行，例如 10,000 点和 100,000 点，其余参数保持一致。

合成图的度分布、属性宽度和热点范围受控，查询只访问 32 个起点，因此属于预热后的热点访问。它不能替代真实业务分布、冷缓存、大结果集、十亿边图、长期泄漏或跨主机容量测试。测试不会清空共享 Doris 缓存，不把 JDBC 返回行数当成 Doris 扫描量。LDBC 的数据、全分片导入、独立结果对照和混合负载入口见[单独方案](ldbc-snb-v1-acceptance.md)。SF1 原触发邻接预算的纯距离用例已由自适应双向搜索在原预算下复验通过，历史失败和其余限制保留，见 [PERF-002](../project/known-issues.md#perf-002ldbc-sf1-的部分-ic13-查询超过默认遍历预算)。

原始报告保存在 `target/`，本机日期化验收记录按仓库规则不提交。仓库保留工具、可复现方法和验收边界。
