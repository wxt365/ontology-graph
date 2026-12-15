# Neo4j 官方 Bolt 接入设计

正式服务使用 `org.neo4j:neo4j-bolt:2026.10.0`，在 Java 21 上运行官方网络层、连接调度、状态机及图结构编码。Netty 固定为 `4.2.19.Final`，避免 Spring Boot BOM 将其降至 4.1。自定义 SPI 调用本项目 `GraphService`，不启动 Neo4j 数据库，不把查询交给 Neo4j Cypher 执行器。

## 正式入口

- [BoltServer](../../src/main/java/org/ontograph/bolt/BoltServer.java)：Spring 生命周期、官方模块装配、启动失败及停机清理。
- [DorisBoltDatabase](../../src/main/java/org/ontograph/bolt/DorisBoltDatabase.java)：数据库/事务/结果 SPI、Doris 执行、查询取消及有界结果额度。
- [BoltAuthManager](../../src/main/java/org/ontograph/bolt/BoltAuthManager.java)、[BoltConnectionLimits](../../src/main/java/org/ontograph/bolt/BoltConnectionLimits.java)：真实认证、连接/消息/时限控制。
- [BoltValues](../../src/main/java/org/ontograph/bolt/BoltValues.java)：项目图值转换为官方 Node/Relationship/Path。
- [OfficialBoltLifecycleTest](../../src/test/java/org/ontograph/OfficialBoltLifecycleTest.java)：原实验中的驱动、关闭与真实 Doris 取消回归。

SPI 调用链为 `BoltGraphDatabaseManagementServiceSPI` → `BoltGraphDatabaseServiceSPI` → `BoltTransaction` → `BoltQueryExecution`/`QueryExecution`/`QuerySubscriber`，由官方 `TransactionManagerImpl` 调用。发现、路由及 SSL 等未开放的基础设施使用显式禁用实现，正式代码不使用 Mockito。

正式合同只开放 **Bolt 5.0、自动提交、只读、bolt:// 直连**；4.4、显式/托管事务、非空书签、事务超时、身份模拟、路由和 TLS 不支持。配置与资源边界见[项目 README](../../README.md#neo4j-驱动接入)。自研 PackStream 仅在测试目录作为畸形消息夹具保留，不进入运行产物。

## 执行回归

使用 JDK 21 的 Maven，无需 Profile：

```sh
mvn -Dtest=BoltServerTest,BoltProtocolBoundaryTest,BoltValuesTest,OfficialBoltLifecycleTest test
```

默认执行合成结果及网络用例。设置 `DORIS_TEST_URL`、`GRAPH_USER`、`GRAPH_PASSWORD` 后，生命周期测试也执行真实 Doris 用例：仅在已有实例中创建随机样例库，验证后清理库和临时映射目录。完整回归与 LDBC 验收范围见[开发状态](../../docs/project/project-status.md#验证边界)。

## 关闭顺序与取消

首次接入发现 `ConnectionMemoryTracker.releaseHeap` 断言：官方连接关闭跟踪器并清零计数后，Netty 继续移除需要释放记账的处理器。只提前移除 Reset/Traffic 处理器未覆盖半握手，追加测试暴露了 TransportSelectionHandler 的同类问题。

现通过官方 `ConnectorListener`/`ConnectionListener` 扩展，在进入关闭状态时关闭自动读取，物理关闭推迟到下一轮 event loop，等待当前解码栈退出；从尾到头移除实际业务处理器，保留官方异常处理器处理尚未完成的写入回调，再由官方连接完成关闭和内存跟踪器释放。[CloseAccountingOrder](../../src/main/java/org/ontograph/bolt/CloseAccountingOrder.java) 针对锁定的 2026.10.0 版本；未修改官方源码、计数或断言。慢读与握手竞争的发现见[专项验收](../../docs/testing/fault-injection-acceptance.md)。升级版本必须重验，当前用例不能穷尽所有竞争场景。

请求级 `QueryCancellation` 经官方事务的终止、回滚及关闭接口传入 `GraphService`、单 SQL 和最短距离执行器。JDBC cancel 在独立虚拟线程执行，覆盖取消先于 Statement 注册的竞争；归还连接前等待取消完成，防止迟到取消影响下一条查询。取消失败保留诊断，连接和网络超时仍是必要保障。

## 许可与验收边界

网络与生命周期测试不能替代大数据容量、持续负载和FE故障演练。升级官方模块时必须重验关闭顺序、消息/结果额度、取消、资源回收及协议拒绝行为。当前组件的已知限制见[功能与发布边界](../../docs/project/project-status.md)和[已知问题](../../docs/project/known-issues.md)。官方依赖的许可信息见对应发行包及 `community/bolt/LICENSE.txt`（GPLv3）。
