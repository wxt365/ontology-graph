# PostgreSQL / MySQL 共享元数据

2026-12-14更新。阶段2第一批接入共享元数据库。Doris继续只存业务点、边和属性；元数据库保存映射、模型、草稿、发布意向和报告、查询定义/修订、看板及卡片。部署时选择PostgreSQL或MySQL之一，所有查询实例指向同一权威写端点。

## 初始化和配置

在独立元数据库中，由部署账号执行对应建表脚本：

- PostgreSQL：[V001__metadata.sql](../../src/main/resources/metadata/postgresql/V001__metadata.sql)。
- MySQL：[V001__metadata.sql](../../src/main/resources/metadata/mysql/V001__metadata.sql)，表使用InnoDB。

V001用于首次初始化空库，随后部署所选数据库目录下的V003__maintenance.sql，基础元数据结构版本为2；可选[持久读取门槛](metadata-reader-floor.md)通过V004准备表和显式冻结命令提升为3。启用集群还须部署V002__cluster.sql。升级步骤、冻结及反向迁移见[元数据维护切换](metadata-migration.md)。启动只检查数据库类型、结构版本和必需表列，不自动执行DDL或导入本地状态。不得在Doris上执行元数据建表脚本。

```sh
export GRAPH_METADATA_MODE=POSTGRESQL
export GRAPH_METADATA_JDBC_URL='jdbc:postgresql://metadata-primary:5432/ontograph'
export GRAPH_METADATA_USER='ontograph'
# 通过部署环境注入GRAPH_METADATA_PASSWORD。
```

MySQL对应`GRAPH_METADATA_MODE=MYSQL`和`jdbc:mysql://metadata-primary:3306/ontograph`。认证、TLS、数据库持久性及主写端点切换按实际部署配置，应用不自行选择副本或提供数据库选主。

| 配置 | 默认值 | 说明 |
|---|---:|---|
| `GRAPH_METADATA_MODE` | `FILE` | FILE保留阶段1单节点存储；POSTGRESQL/MYSQL启用共享库 |
| `GRAPH_METADATA_POOL_MAX_SIZE` | 4 | 独立连接池，每实例1～64 |
| `GRAPH_METADATA_POOL_MIN_IDLE` | 1 | 不超过最大连接数 |
| `GRAPH_METADATA_CONNECTION_TIMEOUT_MS` | 3000 | 借连接期限，250～60000毫秒 |
| `GRAPH_METADATA_VALIDATION_TIMEOUT_MS` | 1000 | 连接校验期限，小于借连接期限 |
| `GRAPH_METADATA_STATEMENT_TIMEOUT_SECONDS` | 5 | SQL、锁等待和本地事务预算，1～60秒 |

元数据库连接池名为`ontograph-metadata`，与`spring.datasource`的Doris连接池分离。网络读期限覆盖SQL超时及回收余量。不得把元数据库连接注册为业务`DataSource`或替换Doris连接池。Bolt读取映射遇到共享库不可用时返回`Neo.TransientError.General.DatabaseUnavailable`，没有启动的查询不自动重放。

未启用集群的共享库实例另有[周期读取准入检查](standalone-reader-admission.md)，初次复查前或读取要求不可确认时拒绝新业务；共享库检查使用原池，FILE使用同一生命周期检查[文件门槛](file-reader-admission.md)。集群模式复用[原心跳门槛自查](cluster-reader-admission.md)。故障被检测后新HTTP业务返回`METADATA_READER_NOT_READY`，原已接受执行的观察与取消保留；底层业务读取仍可能先按下述存储错误返回。

## 事务和读取合同

记录使用阶段1的相对名称作为文档键，保存原JSON字节及SHA-256摘要，原ID、不可变模型摘要、版本和修订规则继续有效。PostgreSQL键列使用`C`排序规则，MySQL使用`ascii_bin`，名称排序与Java的ASCII标识顺序一致。文档正文不依赖数据库JSON重序列化，读取时继续执行原业务校验和摘要检查。

`og_metadata_graph`按图协调写入，首次写入原子创建协调行；事务按图名排序获取行锁，再重新核对预期版本/修订。查询修订历史和当前头、映射历史和当前指针及发布关联各自原子提交。修改跨图看板时，对所属图、旧引用及新引用的目标图一起加锁，重核revision，避免首次新增或移除最后一个引用绕过发布影响检查。事务隔离显式设为READ COMMITTED，写入不自动重试。

工作台在持图锁前完成Doris元数据校验，持锁后重查资产摘要、当前映射和发布标识，再执行短提交。已提交意向重试优先返回原版本，包括等待另一次提交完成的并发重试。查询保存重核映射版本；卡片确认/升级提交重核映射指针、固定查询修订及看板CAS。源表在校验后仍可能发生DDL，跨Doris与元数据库不承诺分布式事务。

每次查询从共享库取得已提交映射，执行期间固定该完整快照。没有进程内映射副本，也不逐键缓存元数据。元数据库暂不可读时返回HTTP 503 `STORE_UNAVAILABLE`，readiness为DOWN；锁/事务预算失败返回503 `SCHEMA_BUSY`。不能根据失败响应推断写入未提交，须按原publicationId、查询修订或看板revision核实。已取得映射的执行仍沿用原查询期限。

`FILE`是显式选择的单节点模式。数据库模式不会创建本地状态副本，也不会因数据库故障自动切回文件。现有文件状态不会自动变成共享数据，须显式使用[冻结迁移工具](metadata-migration.md)。第二批[执行路由与排空](cluster-routing.md)已接入；文末首批记录保留当时的验收范围，不代表后续能力仍未实现。

## 验证方式与已知边界

普通配置/错误边界及文件模式回归使用现有Maven测试。真实元数据库验证需要预先初始化的独立可丢弃库，库名必须以`graph_meta_test_`开头，再显式配置：

```sh
export GRAPH_TEST_METADATA_DISPOSABLE=true
export GRAPH_TEST_METADATA_URL='jdbc:postgresql://127.0.0.1:15432/graph_meta_test_example'
export GRAPH_TEST_METADATA_USER='ontograph'
# 注入GRAPH_TEST_METADATA_PASSWORD，MySQL替换为对应JDBC URL。
mvn -Dtest=MetadataDatabaseTest,SharedMetadataStoreTest test
```

测试使用独立连接池及互不共享的状态路径，覆盖冻结模型/意向、固定查询修订、并发CAS、发布回滚/幂等、跨图引用协调、二进制摘要和分页、锁超时与恢复、独立JVM中断、未提交数据不可见及提交后响应丢失。这里的Doris元数据使用替身，不将该层测试称为真实业务查询。

独立测试库名通过 `GRAPH_PHASE2_DATABASE` 指定，默认 `graph_demo`。另有可复用[双服务HTTP验收脚本](../../tools/phase2_shared_metadata_acceptance.py)。将两个独立服务配置到同一测试元数据库、同一已装载`examples/modern/doris.sql`的独立Doris测试库，设置`GRAPH_PHASE2_DISPOSABLE=true`、`GRAPH_PHASE2_A_URL`、`GRAPH_PHASE2_B_URL`、`GRAPH_PHASE2_HTTP_USER`和`GRAPH_PHASE2_HTTP_PASSWORD`后执行。脚本创建随机图，验证A发布、B恢复提交、读取完整模型与固定旧查询修订卡片、真实Doris返回4人、同基准并发发布只有一方成功及旧意向幂等。此脚本不负责创建数据库、停止服务或删除业务数据，外层测试环境负责清理。

本轮在PostgreSQL 16.15和MySQL 8.0.34的独立容器完成上述双服务HTTP流程，并暂停/恢复临时元数据库，确认新请求503、readiness失败、恢复后读取最近提交版本，未回退文件。Doris未重启。首轮双服务启动因测试脚本30秒冷启动窗口结束，日志显示应用约32秒启动并正常关闭；后续只将启动观察窗口改为90秒，查询、事务和锁期限未调整。这不是冷启动或生产容量SLO证明。

最终共享存储组合在两种数据库各运行11项，均无失败、错误或跳过；普通配置/文件存储/发布/查询资产/卡片和HTTP错误组合55项通过，官方Neo4j驱动与Bolt协议组11项另行通过。各批分别记录，不合称一次全引擎回归。JDBC版本为PostgreSQL 42.7.9、MySQL Connector/J 8.0.33；测试数据库默认隔离分别为read committed、REPEATABLE-READ，适配器在写事务中均显式切换READ COMMITTED。应用查询实例和数据库都只在本机隔离测试环境运行。

收尾检查发现原8080实例直接运行`target`内的构建包，重打包覆盖该路径后出现`NoClassDefFoundError`及页面超时。本轮修复启动方式：先把运行包复制到`.ontograph/acceptance/releases/<SHA-256>/`，核对摘要后从独立只读包重启，`run.json`记录实际`jarPath`。继续使用原Doris库和FILE状态，不把用户数据切换到空元数据库。后续构建不得覆盖正在运行的jar。临时数据库、随机Doris库和测试进程均已清理。

恢复后实际核对工作台HTTP 200、readiness UP、modern version 2、只读计数返回20个顶点及协作看板8张卡片，运行包摘要与记录一致。

这些证据来自同一主机上的独立进程，不证明跨主机故障切换或数据库主备持久性。HTTP执行归属、游标签名和Bolt会话仍由原实例持有，统一入口、实例路由/排空、迁移、混合版本升级及N−1容量验收继续按原设计推进；本批不宣称阶段2完成。
