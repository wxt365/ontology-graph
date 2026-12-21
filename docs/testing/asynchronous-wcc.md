# 阶段3D异步WCC验收

验收对象为[异步WCC](../usage/asynchronous-wcc.md)：有界完整输入投影、独立后台资源、持久作业及结果、REST/Bolt、集群定向和工作台。SCC、PageRank、社区算法及分布式WCC不在本批范围。

## 执行入口

使用Java21和项目Node版本，在仓库根执行；禁止clean，保留原始失败日志：

```sh
mvn -DskipWorkbench -Dtest=WccEngineTest,WccProjectionTest,AnalysisStoreTest,AnalysisJobsTest,AnalysisConnectionsTest,AnalysisJdbcTest,AnalysisRoutingTest,BoltValuesTest test
python3 -m unittest discover -s tools -p test_wcc_export.py
npm --prefix frontend test
npm --prefix frontend run typecheck
```

路由测试在本机临时端口启动受控HTTP服务，需允许回环监听。AnalysisStoreTest用独立JVM回读记录，检验不同Map迭代随机种子下的持久摘要；不只是在同一个对象上重新取值。

配置DORIS_TEST_URL（Doris MySQL协议根连接）、GRAPH_USER及GRAPH_PASSWORD后：

```sh
mvn -DskipWorkbench -Dtest=WccDorisTest test
mvn -DskipTests package
python3 tools/check.py --groups browser --browser-cases wcc-jobs --report target/wcc-browser.json
```

复用用户已有Doris，每个测试使用随机独立库并在结束时清理，不新增、停止或重启FE/BE。浏览器默认使用Playwright配套浏览器；本机已有版本可由WORKBENCH_CHROMIUM_PATH显式指定。浏览器入口启动专用应用、独立临时元数据/作业目录，结束时一并清理。原始日志、生成观察和报告留在target，不提交。

## 判定矩阵

| 范围 | 必须证明 | 主要入口 |
| --- | --- | --- |
| WCC正确性 | 250组随机图与独立无向BFS成员集合一致；输入/边排列不改变结果；成员最小身份代表与规模正确 | WccEngineTest |
| 图结构 | 链、星形高出度、断开分量、自环、平行边、孤立点、空图及无边映射的纯顶点模型完整返回；同源ID的不同身份不合并 | WccEngineTest、WccDorisTest |
| Doris投影 | 原生复合键/LARGEINT无损，主/子标签成员有效，重复物理行不放大，悬空边不进入，冻结顶点外端点或冲突边拒绝 | WccDorisTest、WccEngineTest |
| 完整性/预算 | 顶点、边、工作集、单行、结果、磁盘、保留作业数及队列分别超限失败；非成功时不暴露部分页 | WccEngineTest、AnalysisStoreTest、AnalysisJobsTest、WccDorisTest |
| 生命周期 | 持久接收及幂等；改参/主体/跨图/活动删除拒绝；排队取消不借连接；失败后新请求可运行 | AnalysisJobsTest、WccDorisTest |
| 取消故障 | 任务离队后分别注入结果清理失败与终态落盘失败，不得报告已取消或永久占用名额。恢复后按原标识核实中断，已被工作线程取走的任务由该线程负责收尾 | AnalysisJobsTest |
| 存储边界 | 首次记录因预算被拒后，立即用另一个 UUID 占用唯一名额，重启后仍可读。记录已写入但提交方未获成功确认时，按原标识回查，不能重复执行。缩小目录条目上限，覆盖页、删除凭据、原子替换预留和重启，验证旧标识不能重放，未知文件不会被当作临时文件删除 | AnalysisStoreTest、AnalysisJobsTest |
| 并发访问 | 阻塞成功结果页读取时仍可查状态，删除须返回 ANALYSIS_READING。读页失败后可删除。列表已读取到期记录时并发删除，过期处理不得重建记录 | AnalysisJobsTest |
| 真正在途取消 | 先通过Doris进程列表确认本次投影SQL，再请求取消，观察CANCELLED及分析池借出归零；后续合法作业成功 | WccDorisTest |
| 总期限 | 低总期限遇到真实慢视图时FAILED/ANALYSIS_TIMEOUT，连接归还；CPU检查点的过期及取消不返回成功前缀 | WccDorisTest、WccEngineTest |
| 持久化 | 独占目录、原子结果先于成功标记、页/记录摘要校验；重启成功结果保留，非终态INTERRUPTED且无部分结果 | AnalysisStoreTest、AnalysisStoreProbe、WccDorisTest |
| 保留与删除 | 到期EXPIRED、页清理，终态显式删除释放配额，旧标识重放410；恢复不能重新执行旧作业 | AnalysisJobsTest、WccDorisTest、wcc-jobs.mjs |
| 分页/导出 | 游标绑定作业摘要，完整读取不缺行；完整导出核对行数/版本/摘要，缺页、循环、失败或停止不交付完成文件 | AnalysisStoreTest、analysis-jobs.test.mjs、test_wcc_export.py |
| 两协议 | REST及官方驱动提交、状态/结果页完整消费，使用同一主体、投影与持久记录 | WccDorisTest |
| 集群归属 | 按可信配置节点单跳，保留分页查询串；排空仍可控制，未知目标和循环转发拒绝，不读成员表或重放 | AnalysisRoutingTest |
| 工作台 | 显式选择标签和关系、UUID收据、进度/错误、页面重开、结果查看、JSONL导出、删除与拒绝旧ID | frontend/e2e/wcc-jobs.mjs |
| 回执与版本 | 暂扣已有作业状态，丢弃新提交的成功回执，再放行旧响应。只能按原 UUID 恢复新作业，且只提交一次。同图发布新版后需按最新映射重新选择投影 | frontend/e2e/wcc-jobs.mjs |
| 响应识别 | 图名为 analysis、节点名为 queries 时，按完整资源路径和 HTTP 方法区分作业、发布记录、默认看板及删除回执 | frontend/test/response.test.mjs |

## 历史记录与并发读取对照

使用隔离目录和受控数据源，预置 1,000 份终态记录和一个含 1,000 行、约 1.4 MB 的成功结果页。一个作业阻塞在取连接阶段，另外两个客户端分别循环读取结果页和每页 100 项的列表。主客户端逐次提交、查运行作业状态、取消排队作业，共 200 轮。每次核对取消终态，确认只有运行作业实际借连接。

分别记录状态和取消的 P50、P95、P99、最大值以及同期读页和列表次数。使用相同存储、资源限制和负载顺序独立运行两版，保留所有批次。该对照包含本地文件同步与锁竞争，不能从单轮差值推算生产延迟或 Doris 查询容量。

## 中等静态图观察

WccDorisTest的中等投影包含20,001个顶点、20,000条逻辑边：10,000点链、10,000点星形和一个孤立身份上的自环，另有平行边。预期三个分量，成员规模分布为20,000行的componentSize=10000及1行的componentSize=1。测试完整读取所有结果页，不用只核对摘要里的行数替代内容验收。

每轮将实际状态及load/compute/write时间、SQL/JDBC数、工作集估算和结果字节写到独立target观察文件。该用例是单作业短窗及正确性观察，不设通用QPS门槛、不采集Doris Profile，扫描行数保持未知。工作集计量是估算，不是实际堆峰值；更大图、并发作业对在线查询的影响、冷缓存、持续负载、跨主机卷恢复和目标部署SLO需独立测试。

较大合成图、与在线查询叠加、SF1 人员关系子集和同名节点本机卷恢复另见[联合验收](phase-3-analysis.md)。

普通Java/旧协议回归应与专项结果分别记录；跳过、失败和后续成功复验不能合并为一个完整通过数字。本批不要求一小时测试，也不替代3A的PERF-006容量跟踪。
