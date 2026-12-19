# 阶段三算法验收

[3A 多源搜索与聚合](phase-3a-capacity.md)使用独立的双协议负载和 10% 繁忙率上限。本文覆盖 3B～3D，报告只代表所测图、单实例和短窗口。使用 Java 21、已有 Doris、Node.js 和安装了 Neo4j 驱动的 Python。所有命令从仓库根目录运行。通过环境提供 JAVA_HOME、DORIS_TEST_URL（不含库名的 JDBC 根连接）、GRAPH_USER、GRAPH_PASSWORD。仅在允许创建和删除独占随机测试库的环境执行。

## 功能与存储

```sh
mvn -B -Dtest=WeightedShortestPathTest,WeightedShortestPathDorisTest,WeightedPathAssetsTest,RuntimeCapabilitiesTest,RuntimeCapabilityReviewTest,LocalGraphAnalysisDorisTest,LocalAnalysisAssetsTest,WccDorisTest,AnalysisRoutingTest package
python3 tools/check.py --groups browser --browser-cases weighted-path,paths,local-analysis,reachability-assets,wcc-jobs --report target/phase3-browser.json
python3 -m unittest discover -s tools -p 'test_phase3*.py'
```

- 3B 的 30 组随机有向多重图用整数分的 Floyd–Warshall 独立对照全部点对。另测零环、平行边、反向路径、精确大整数、冲突、资源限制、取消和总期限。真实 Bolt 在权重投影期间发送 RESET 或断开连接，检查活动查询、语句、取消任务及连接归零，再执行在线查询。真实 Doris 用复合键、子标签成员、悬空边、DECIMAL、LARGEINT 及不可达负权反例验证投影。
- 加权资产必须经过保存、重启重开、执行、固定卡片刷新、改成本绑定后旧参数与卡片拒绝、显式修订恢复、实际列改成浮点再次拒绝。浏览器使用专用 DECIMAL 视图，覆盖不可达和可达两种方向及交给编辑器保存。
- [升级预检](../usage/runtime-capabilities.md)须用真实导出的加权路径资产快照对照能力接口。当前实例声明 `weighted-path-assets-v1` 时应通过，模拟旧实例仅缺少该项时须返回 `UNSUPPORTED_CAPABILITY`。这组回环测试不代替真实集群升级。
- [3C 局部关系分析](local-graph-analysis.md)和[3D 异步 WCC](asynchronous-wcc.md)各自的正确性、失败和协议断言继续独立执行。

用可信的阶段 3A 历史 JAR 指定 GRAPH_TEST_PHASE3A_JAR（绝对路径），执行以下检查。工具为两个元数据库分别启动和清理独占容器。旧包只装入自身的项目类，依赖库使用当前测试类路径。旧读取器在门槛提升前必须能验证共享库，提升后必须拒绝。当前读取器须能在显式确认能力与摘要后完成文件到共享库、第二个连接池读取、反向导出和文件恢复。未提供旧包时只验证当前读取器，不能声称验证了新旧版本互操作。

```sh
python3 tools/check.py --groups postgresql,mysql --metadata-containers --report target/phase3-storage.json
```

## 双协议负载与作业恢复

将 SF1_DYNAMIC 设为 SNB Interactive v1 的 SF1 CsvMergeForeign 动态数据目录，包含 person_0_0.csv 和 person_knows_person_0_0.csv。输出目录须不存在。

```sh
GRAPH_PHASE3_DISPOSABLE=true python3 tools/phase3_analysis_capacity.py \
  --jar target/doris-graph-0.1.0-SNAPSHOT.jar --sf1-dynamic "$SF1_DYNAMIC" \
  --seconds 30 --output target/phase3-analysis
```

[负载器](../../tools/phase3_analysis_capacity.py)使用[3A 生成规则](phase-3a-capacity.md)及[扩展夹具](../../tools/Phase3AnalysisData.java)。8 个在线执行额度，业务、健康、后台池最大连接数分别为 8、1、1。一个 REST 客户端和一个 Bolt 客户端分别完整消费并校验每条响应，失败不重放。单独预热后执行三个窗口，每个窗口为指定秒数，收尾时等待已提交的请求完成。

| 窗口 | 输入与核对 |
| --- | --- |
| 3B | 4,096 点的诱导视图，边成本均为 0.25。从 0 到 128，逐步前进 4，唯一最优顶点序列共 32 跳，总成本 8。核对每条边的实际方向。四段耗时均值包含各协议一次预热。 |
| 3C 在线基线 | 40,000 点、99,998 条逻辑边。1 与 2 的出邻居交集 3、并集 5。顶点 0～63 的诱导图含 0 的自环，1～64 的拓扑序严格递增。 |
| 3C 同负载叠加 3D | 每次提交两个全图 WCC，默认一个独立后台线程依次处理。完整核对每个分量成员并删除终态作业。预期一个 39,998 点分量和两个孤立点。报告同时保存作业进度、池占用和在线吞吐、P50/P95/P99。 |

单独导入 SF1 的 9,892 个 person 和 180,623 条 knows。用独立无向遍历逐页比对顶点、最小代表和分量大小。保留成功作业，再提交另一份，在确认其处于活动状态后强制结束本轮专用 Java 服务。复制独立作业目录到新位置，由同名节点新实例打开。逐页重查原成功结果，原非终态必须为 INTERRUPTED。再次在线统计 person，总数须不变，随后检查连接、语句、查询、队列及 Bolt 缓冲归零并清理随机库。

本机复制目录只覆盖进程退出和同名节点挂载原卷的恢复逻辑。物理跨主机存储、冷缓存、持续一小时或更长时间、生产容量、全套 LDBC 均未由此验证。两个顺序窗口只能用于观察，不能由单次差值推断长期影响。Doris 扫描行数未采集。
