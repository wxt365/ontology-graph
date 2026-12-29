# 多实例入口、执行归属与排空

2026-12-12。阶段2第二批实现。各查询节点直接访问同一Doris和同一PostgreSQL/MySQL权威元数据库；不依赖Redis或Hazelcast。业务元数据见[共享存储](shared-metadata.md)，迁移与结构升级见[维护切换](metadata-migration.md)。本合同支持2～256个配置节点，不把两节点作为部署上限。

## 节点配置和入口

部署前按顺序执行所选数据库目录下的V001、V002、V003脚本。V002仅为集群增加成员和执行归属表；V003为文件迁移与写入冻结增加维护闸门，元数据版本为2。应用不自动执行DDL。可选[持久读取门槛](metadata-reader-floor.md)启用后，新版集群在首次登记、周期心跳及RESUME重新检查；失败关闭本地新准入，详见[运行中门槛检查](cluster-reader-admission.md)。

```yaml
graph:
  cluster:
    enabled: true
    node: node-a
    peers:
      node-a: http://host-a:8080
      node-b: http://host-b:8080
      node-c: http://host-c:8080
```

各节点的清单相同，`node`各自唯一。所有HTTP/Bolt入口必须配置各自服务账号；匿名FILE节点不能混入集群入口。跨主机监听地址、TLS和网络访问范围由部署方显式配置，管理端口继续独立回环监听。可信地址只能是含端口的HTTP(S)根地址，客户端不能指定代理URL。增加尚未配置的节点须先更新各节点及入口的清单，再使新节点接流。

可信同伴地址在节点退出、重新加入期间仍须指向同一逻辑节点。容器验收使用本轮专用子网的固定地址，避免离线名称被解析到测试网络外；生产部署须核对实际解析结果与受信服务地址一致。

`tools/phase2_haproxy.py`根据无凭据的节点清单生成HTTP和Bolt入口配置：

```json
{"nodes":[{"name":"node-a","http":"http://host-a:8080","boltPort":7687},{"name":"node-b","http":"http://host-b:8080","boltPort":7687}]}
```

```sh
python3 tools/phase2_haproxy.py nodes.json haproxy.cfg --address 0.0.0.0
# 由部署环境注入GRAPH_CLUSTER_CHECK_AUTH='Basic <服务账号的Base64值>'。
haproxy -c -f haproxy.cfg
haproxy -W -db -f haproxy.cfg
```

生成器默认HTTP端口18080、Bolt端口17687。模板使用明文HTTP后端，TLS终止和跨主机证书须在目标环境单独配置验证。入口关闭自动重试和redispatch；应用内部也不自动重试或跟随重定向。服务刚加入时先通过健康探针，不能未经检查直接接流。入口本身的多副本、地址漂移和配置发布不是查询节点选主功能。

| 通道 | 探针及行为 |
|---|---|
| 普通查询、资产管理及新Bolt连接 | `/cluster/ready`；只有READY且本地租约仍有效才200 |
| 已预留执行、邻居续页 | 独立HTTP后端，`/cluster/live`；排空节点仍参与定向 |
| 执行预留、状态、摘要、取消 | 第三个独立HTTP后端，`/cluster/live`；不与等待结果的连接共用额度 |
| 已有Bolt连接 | 留在原节点；探针摘除不关闭旧TCP连接，允许原PULL/DISCARD/RESET收尾 |

读取代码能力可直连`GET /runtime/capabilities`，同样沿用业务认证且排空时不转发；[升级预检](runtime-capabilities.md)核对各指定实例的启动代次及配置名单。它不访问成员表，也不替代依赖健康检查、租约或部署冻结。

两种业务探针沿用HTTP认证。`/cluster/live`表示该代次的已有工作仍可定向，不代表可以接受新查询。所有节点排空时仍保留旧工作通道，新预留返回503。

出现`CLUSTER_NOT_ACCEPTING`时，按同一节点/时段核对健康诊断和租约，而不是直接重放查询。`Doris健康校验失败`日志的`stage`区分借连接（ACQUIRE）、身份/选库SQL（IDENTITY）与连接归还（RELEASE），记录异常类别、白名单SQLState、耗时及池活跃/空闲/等待快照；`-1`表示未知。健康探针使用独立的`ontograph-doris-health`池，最多1个连接，日志快照对应此池；业务池占满不应消耗这个探针连接。集群日志另区分元数据读取门槛、Doris健康以及成员续租/执行归属刷新/清理阶段，并报告超过原租约的续租响应。日志不包含异常正文、堆栈、地址、账号或查询参数。池快照仅是失败后的观察，不足以唯一归因；没有出现日志也不能排除租约过期或调度停顿。失败关闭准入、原租约和业务查询预算不变，总连接预算见[资源说明](resource-budgets.md#doris连接池)。

## 归属与失效

启动生成唯一实例UUID。HTTP账本、游标签发与成员登记共用该代次。成员名称可以复用，实例代次不能复用。成员租约由元数据库计时，本地同时使用单调时钟及墙钟，并从发起续期前计算有效期，避免机器休眠或数据库响应延迟延长接单许可。

故障退出后的同名恢复先确认原进程已经停止，再等待权威元数据库中的旧租约到期；旧代次仍持有有效租约时，新实例会拒绝登记。正常排空并登记STOPPED后，可按原滚动更换流程启动新代次。入口摘除或一次转发失败不能单独证明旧租约已经失效。

首次预留以认证主体摘要、图、执行UUID为唯一键，登记原实例与绑定路径。共享登记完成后建立本地预留，再确认共享记录，才允许RUN。登记成功而本地预留未完成时可在原实例恢复；已经确认而本地账本消失时返回未知/不存在，不能用同一UUID重建执行。相同UUID可存在于不同图或不同主体下，续期也按完整键隔离。

接收节点在认证授权之后读取归属，最多转发一次。只可访问配置清单里的可信节点；核对主体、图、路径与实例头，不接受跨代次接管。请求、响应、代理时间和连接均有上限；转发异常返回`EXECUTION_OWNER_UNAVAILABLE`，不据此宣称原查询停止。用户明确重新执行时使用新UUID。

`X-Ontograph-Execution-Instance`继续用于状态、摘要、取消、RUN及邻居续页。邻居第一页返回`instanceId`；下一页的预留和执行均带同一签发提示。新续页遇到签发者排空时提示从第一页重来；排空前已预留的续页可以继续。原实例死亡后密钥与游标不迁移。

已确认的本地执行可在元数据库故障时直接读取状态或取消；新的登记仍拒绝。归属保留具有期限，不能把UUID当成永久去重凭据。终态仍沿用HTTP账本保留期，页面应在原期限内回读；到期404表示未知，不能解释为取消成功。

## 排空与滚动更换

在原节点的独立回环管理端口调用：

```sh
curl http://127.0.0.1:8081/actuator/graphcluster
curl -X POST http://127.0.0.1:8081/actuator/graphcluster \
  -H 'Content-Type: application/json' -d '{"action":"DRAIN"}'
# 截止前可以显式恢复：{"action":"RESUME"}
```

DRAIN先停止本地新认领和新Bolt RUN，保留原执行、原预留及取消通道。落到排空接收节点的全新预留可登记到其他READY节点，不在该节点认领。重复DRAIN不延长期限；截止后不能恢复当前代次。截止触发一次Spring上下文关闭，复用既有HTTP/JDBC/Bolt取消和资源回收，不直接强杀进程。

2026-12-12修复心跳阻塞截止的问题：截止使用独立调度线程，开始排空时先登记本地期限，再等待成员状态写入。Doris检查、元数据库续期和清理均不持本地状态锁；status可独立回读。DRAIN、RESUME、关闭以状态代次核验迟到结果，停止状态不可逆；迟到心跳、过期RESUME或启动登记不能恢复STOPPING。截止保证进入停止和上下文关闭流程，不承诺外部数据库或完整资源销毁在该毫秒点全部完成。

`ClusterLifecycleTest`使用可控依赖覆盖健康检查阻塞、元数据库心跳阻塞、迟到RESUME、旧计时器取消与再次排空、排空命令等待旧心跳、启动登记迟于关闭、启动健康检查返回晚于关闭，共7项；`WorkAdmissionTest`额外验证停止后续租、排空及失败通知均不能复活准入。测试不启动Doris，也不替代跨主机故障演练。

滚动更换时先排空，再由进程管理器停止/更新原节点，等待旧代次退出，使用固定且独立的运行jar启动新代次，通过就绪探针后恢复接流。不要从会被下一次构建覆盖的`target`路径运行。没有兼容版本对证明时，不能宣称任意新旧应用可以混跑；V001旧结构到V003结构的首次切换采用暂停写入窗口。

| 配置 | 默认值 |
|---|---:|
| `GRAPH_CLUSTER_ENABLED` | false |
| `GRAPH_CLUSTER_NODE` | 空，启用时必填 |
| `GRAPH_CLUSTER_HEARTBEAT_MS` | 1000 |
| `GRAPH_CLUSTER_LEASE_MS` | 15000 |
| `GRAPH_CLUSTER_RECOVERY_MS` | 3600000 |
| `GRAPH_CLUSTER_DRAIN_MS` | 60000 |
| `GRAPH_CLUSTER_PROXY_TIMEOUT_MS` | 60000 |
| `GRAPH_CLUSTER_MAX_FORWARDED` | 8，每实例分别给数据和控制通道 |

恢复期须覆盖预留期限、终态保留及成员租约。入口探测、最大查询、代理及排空预算须按实际部署协调，默认值不是故障切换SLO。

## 复验范围

`tools/phase2_cluster_acceptance.py`用于预配置的可丢弃集群；需要显式`GRAPH_PHASE2_DISPOSABLE=true`、A/B/C/入口及三个回环管理URL和服务账号。各阶段创建随机图，不删除业务数据。通过 `GRAPH_PHASE2_DATABASE` 指定已装载夹具的库，默认 `graph_demo`。外层环境负责装载modern及探索/慢查询夹具，启动/退出节点，按阶段保存状态并清理随机库。脚本的`--help`列出阶段与状态文件参数。

`ClusterEntryDorisTest`使用官方Neo4j Java驱动及真实HAProxy TCP入口。显式`GRAPH_TEST_CLUSTER_DISPOSABLE=true`后，提供`GRAPH_TEST_CLUSTER_BOLT_URI`、测试图、Bolt账号、管理端点及私有统计套接字；测试观察原连接归属，验证排空后的旧结果消费、新RUN拒绝及新连接分配。普通`BoltServerTest`继续覆盖协议和资源边界。

跨主机网络中断、入口主备、元数据库主备持久性和N−1容量需在目标部署另行验收。本机多进程的成功结果不代替这些证明；持续负载与Doris FE演练保持原暂停状态。

`tools/phase2_capacity_probe.py`提供后续容量演练的有界采样，不自动停节点或操作FE。显式设置`GRAPH_PHASE2_DISPOSABLE=true`、`GRAPH_PHASE2_ENTRY_URL/HTTP_USER/HTTP_PASSWORD`，将只读请求JSON放在本地文件后，分别采集单节点基线、N节点和退出一个节点后的N−1数据：

```sh
python3 tools/phase2_capacity_probe.py --label n-minus-one --graph test-graph \
  --request read-query.json --expected-result expected-result.json --require-complete \
  --output n-minus-one.json --concurrency 4 --seconds 30 --samples 100000 \
  --event-marker ./drain-observed.marker
```

外层演练在DRAIN或故障动作发生时创建本次新的事件标记。报告记录探针发现标记的时间、之后最后失败、最终连续成功段的起始时间、成功吞吐、全部/成功请求P95及错误分类，采样不足时恢复时间为null。事件发现时间不等于真实故障发生时刻，连续若干成功也不是持续生产可用性的证明。可用`GRAPH_PHASE2_MANAGEMENT_URLS`提供逗号分隔的运维根地址，记录各节点`ontograph-doris`池的活跃连接采样峰值；未采集则null，这不是Doris全局连接峰值。报告不包含认证、查询原文、参数或结果。当前只完成统计逻辑测试，未运行持续负载，目标容量和SLO仍待实测。

本轮PostgreSQL 16.15及MySQL 8.0.34分别完成同机独立进程的A/B/C加入、排空、强制退出、同地址新代次恢复、控制额度及全节点排空测试，官方驱动分别经HAProxy 3.2.28 TCP入口通过。PostgreSQL入口另通过真实浏览器的邻居续页签发头及取消/响应丢失恢复。首轮两种数据库均在最后的退出检测超时：应用日志已完成资源关闭，父夹具未轮询回收退出子进程；修正父进程回收后按原期限整批重跑通过。较早C场景曾因人工间隔超过终态保留期失败，夹具改为场景内创建新原实例执行，未延长业务保留期限。Docker Hub拉取HAProxy超时，本机使用官方网站源码、核对官方SHA-256后构建的原生二进制；未将失败拉取称为镜像运行验证。

采样器现核对独立预期的完整结果，并给出P99、繁忙比例及采样完整性；样本提前耗尽、结果错误或缺少预期不能取得容量评审资格。`--require-complete`在不满足时保留报告并返回非零，`capacityAccepted`始终为false。故障窗口和稳定N−1窗口分别记录，详见[阶段二验收矩阵](../testing/phase-2-ha-acceptance.md)。这些工具检查不改变上述历史演练范围。
