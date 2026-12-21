# 异步WCC弱连通分量

阶段3D提供独立后台WCC作业，忽略边方向找出所选图范围的弱连通分量，包含孤立点。Doris仍是唯一图数据后端；计算结果独立交付，不写回业务表，不改变模型或当前映射。单机FILE模式不增加元数据库。

## 创建与观察作业

工作台选择图后打开“图分析作业”，展开“新建分析作业”，明确选择顶点标签和关系类型。范围是Doris中的所选标签集合，不是画布当前显示的节点。确认版本后提交，页面保留UUID，再观察进度；刷新页面可以从作业列表或原UUID恢复读取，不重新提交。

提交响应丢失时，先在原图、原节点按原 UUID 读取。待确认期间工作台锁定其他作业的选择，迟到的旧状态不会替换待确认标识。结束恢复不会取消后台任务。若服务明确返回映射版本冲突，工作台会重新读取映射。刷新作业列表也会检查映射。版本发生变化后需重新核对顶点和关系再提交。

REST路径前缀为`/workbench/api/graphs/{graph}/analysis`，沿用业务HTTP认证：

| 方法与路径 | 作用 |
| --- | --- |
| GET `?node={ownerNode}&after={uuid}&limit=20` | 指定节点的保留作业列表；不传node时返回接收实例的本地列表，含availableNodes供显式选择 |
| PUT `/{ownerNode}/{jobId}` | 提交调用方生成的UUID及完整投影，成功接收返回202及状态，不等候计算完成 |
| GET `/{ownerNode}/{jobId}` | 回读持久状态和实际进度 |
| POST `/{ownerNode}/{jobId}/cancel` | 请求停止；读取原状态直到终态，不自动提交替代任务 |
| GET `/{ownerNode}/{jobId}/results?after={cursor}&limit=100` | 成功后读取结果页；limit为1～1000，还受2MiB响应行负载限制 |
| DELETE `/{ownerNode}/{jobId}` | 显式删除终态作业和结果；活动作业返回409，正在读取结果时返回409 `ANALYSIS_READING`，等读取结束后再删除 |

提交使用严格JSON及既有HTTP请求体预算；取消只接受空正文或空JSON对象，正文最多4KiB。提交正文示例：

```json
{
  "mappingVersion": 1,
  "vertexLabels": ["person", "software"],
  "relationshipTypes": ["knows", "created"],
  "sourceVersion": "optional-stable-source-release"
}
```

vertexLabels要求1～32个不同技术标签，relationshipTypes必须显式提供0～32个不同关系类型；空数组表示不使用边、每个所选顶点独立成分量，支持没有边映射的纯顶点模型，不是隐式选择全部关系。工作台须明确勾选“不使用关系”才可提交空关系口径。所选关系两端的主身份域必须包含在选中顶点范围中。版本是提交时的当前发布版本；若不一致返回409，不能静默改用最新映射。接收后持久保存所用映射，排队期间的新发布不会修改原作业输入。

同一节点上的UUID绑定图、认证主体和完整投影。重复PUT相同输入回读原记录，修改输入返回409，不再次查询Doris。响应丢失后应GET原节点和UUID；新UUID代表新作业，不能作为自动重试。显式删除保留少量归属摘要凭据，旧UUID再PUT返回410，避免删除后重放。凭据也计入磁盘额度，不按普通作业列表返回。

## 投影、结果与一致性

选中标签按完整主身份去重。主/子标签共享身份时合并，其他标签的相同源ID仍是不同顶点；复合键和LARGEINT不丢精度。顶点全部枚举，因此包括孤立点。只读取所选关系中两端均在所选范围、并满足映射端点成员资格的边；悬空边排除，重复物理行去重。不同身份的平行边和自环保留在输入摘要中，但不增加连通分量；同一边身份的冲突端点使整条作业失败。

结果按elementId稳定排序，每个顶点一行：

| 列 | 含义 |
| --- | --- |
| elementId | 含图作用域的规范顶点身份 |
| componentId | 此次分量成员中最小的elementId，仅是本次结果代表，不是长期业务标识 |
| componentSize | 此分量内的不同顶点数 |

没有节点时成功返回零行、零个分量。作业必须完整加载并计算，超限整条失败，不提供截断成功或部分分量。每页返回columns、rows、nextAfter、inputDigest、mappingVersion；游标绑定原作业及输入摘要，不得跨作业或自行修改。最后一页nextAfter为null，累计行数应与resultRows一致。

状态包含projection、ownerNode、ownerInstance、时间、progress、failure、结果行数/字节数/分量数、inputDigest和mappingDigest。progress记录实际观察的顶点/边、SQL调用、JDBC行、工作集估算以及load/compute/write/elapsed毫秒，不给出假定扫描总量的完成百分比。SQL/JDBC累计包含本次元数据读取；JDBC行数不是Doris扫描行数，未采集Profile时后者未知。阶段累计与总耗时之间还包含状态落盘、借连接及调度开销。

输入摘要包含冻结投影的完整身份和真实边方向；映射摘要包含明确范围、映射版本、读取绑定及实际列类型。sourceVersion是可选的调用方说明，不是源端一致性证据。多条SQL为`MATERIALIZED_OBSERVATION`，不代表Doris同一时点快照；发现边指向本次冻结顶点集合外的新身份时失败。需要时点一致性时，调用方应提供已冻结的源版本或不可变表/视图，并在该输入上验收。

## 状态、取消与重启

| 状态 | 含义 |
| --- | --- |
| QUEUED | 已持久接收，等待独立作业线程 |
| LOADING | 元数据验证及流式加载有界顶点/边投影 |
| COMPUTING | 在完整投影上进行并查集和摘要计算 |
| WRITING | 分页保存结果，尚不可读取 |
| CANCEL_REQUESTED | 已请求取消，资源关闭尚未确认 |
| SUCCEEDED | 结果页及其摘要完整提交，最后提交成功记录 |
| CANCELLED | 作业结束并完成本地资源退出；取消/关闭失败不会报该状态 |
| FAILED | 源端、预算、期限或持久化失败；查看固定错误类别及限制，不自动重试 |
| INTERRUPTED | 重启发现原非终态，或持久状态无法完整确认；不自动重跑 |
| EXPIRED | 已到保留期，结果被撤销并清理 |

排队任务可以立即取消；在途SQL使用既有JDBC取消机制，CPU循环、摘要及写页检查同一取消信号和总期限。CANCEL_REQUESTED不等于Doris已停止；取消或资源关闭失败记为FAILED及CANCEL_UNCONFIRMED。网络读取失败只表示当前状态未知。

总期限从后台开始运行时计时，不包含排队时长；在元数据、SQL、计算及写页检查点生效。SQL还有独立秒级超时，连接和网络期限复用连接配置；不能将毫秒总期限理解为操作系统文件同步或网络调用可按该毫秒硬中断。默认关闭期限内等待任务退出；未能退出时不释放作业目录锁给其他进程。

作业存储默认位于元数据目录的同级“目录名-analysis/{ownerNode}”，可用graph.analysis.state-dir指定根。每个节点目录必须位于持久卷且由该节点独占；不与元数据目录嵌套。应用使用目录锁、记录/页摘要、文件同步及原子替换，禁止内部符号链接。重启保留成功结果和原ownerInstance；其他非终态变为INTERRUPTED，清除未完成产物，不恢复执行。

作业和结果不进入模型/工作台元数据快照，使用FILE或共享元数据库时都遵循此合同。迁移或备份作业需先停止该节点并完整保存其独立分析目录；只迁移元数据库不携带作业结果。不要把两个进程指向相同节点目录。

## 集群归属

REST路径的ownerNode只接受部署中配置的可信节点名。入口单次转发到该节点，保留结果页查询串，不跟随重定向、不自动重试、不接受任意目标URL。列表按显式节点分页，避免随机入口让保留作业看似消失。每页至多扫描max(20,limit×4)个槽位且不超过400个，其他图/主体槽位也消耗扫描额度；空items但nextAfter非空时仍可继续翻页。已有作业的状态、取消和结果在排空时仍可达；新作业由所有者检查新工作准入。

启用3D前须将所有可能接收该入口的节点升级到支持本接口的版本；元数据读取能力接口不单独证明WCC作业API兼容。

同名节点重启后必须挂载原卷，才能读取原结果和中断状态。所有者暂不可达时返回归属不可确认；其他节点不接管或重新执行该作业。卷丢失返回404，不捏造完成状态。这是单节点执行的集群定向合同，不是分布式WCC或作业自动故障转移。

## Bolt管理过程

通过官方Neo4j驱动可使用固定过程，只有一个同名options对象。REST与Bolt调用同一个服务和状态/分页合同。请求连接应指向ownerNode对应实例；Bolt不做跨节点管理过程转发。两协议账号相同时可观察同主体作业，其他主体不能读取。排空期间Bolt继续遵循既有新RUN拒绝规则，可用REST观察或停止原作业。

```cypher
CALL algo.wccSubmit($options)
CALL algo.wccStatus($options)
CALL algo.wccCancel($options)
CALL algo.wccResults($options)
```

提交options为`{ownerNode,jobId,projection}`；状态/取消为`{ownerNode,jobId}`；结果为`{ownerNode,jobId,after?,limit?}`。前三者返回单列job收据，结果返回单列page映射。普通查询入口的version为该次请求所取当前映射版本，实际WCC输入版本以job.projection.mappingVersion或page.mappingVersion为准。

提交和取消管理持久异步作业，不表示写入Doris。断开Bolt或RESET只结束当前收据/页面响应，不撤销已提交作业；应调用wccCancel并确认终态。管理过程不开放为自动刷新查询资产或固定卡片，以免刷新产生新作业；结果文件和原UUID是本批复用入口。

## 导出与保留

页面支持逐页导出JSONL。支持文件保存API的浏览器直接流式写文件；其他浏览器提供至多64MiB的内存下载，超出时使用下面的命令行工具。导出只读取成功结果，不重新查询Doris；停止导出不取消后台作业。文件首行为冻结作业依据，随后每行一个结果数组，最后必须存在`completed:true`、总行数和inputDigest的完成标记；缺少完成标记的文件不能作为完整结果。

```sh
python3 tools/wcc_export.py \
  --base-url http://127.0.0.1:8080 \
  --graph modern --node local --job YOUR_JOB_UUID \
  --output target/wcc-result.jsonl
```

账号通过GRAPH_HTTP_USER、GRAPH_HTTP_PASSWORD环境注入。工具不自动重试、不跟随重定向，逐页校验版本/摘要/游标/总行数，保留整数精度；仅在全部完成后原子新建输出文件，失败删除临时文件，不覆盖已有文件。

终态默认保留24小时。后台每秒至多维护32份作业，到期也会在状态/结果读取时检查；先持久标记EXPIRED再清理结果，状态保留供确认；明确删除终态作业后释放作业数量配额，删除凭据保留并计入磁盘额度。活动作业不能到期删除。清理失败会停止新提交并反映在analysis健康检查，后续维护复查成功可恢复。

## 独立资源配置

下列配置均在`graph.analysis`下，重启生效。默认新增至多1个Doris作业连接：8业务＋1健康＋1作业，常规池合计最多10个，另计驱动取消及元数据库连接。不会扩大在线查询额度或借用健康池。

| 配置项 | 环境变量 | 默认值 | 允许范围 |
| --- | --- | ---: | --- |
| state-dir | GRAPH_ANALYSIS_STATE_DIR | 元数据目录同级自动路径 | 独立目录，不得与元数据目录嵌套 |
| workers | GRAPH_ANALYSIS_WORKERS | 1 | 1～8，亦为独立池最大连接数 |
| max-queued | GRAPH_ANALYSIS_MAX_QUEUED | 4 | 0～128 |
| max-jobs | GRAPH_ANALYSIS_MAX_JOBS | 128 | 1～10000，至少workers＋max-queued |
| max-vertices | GRAPH_ANALYSIS_MAX_VERTICES | 100000 | 1～10000000 |
| max-edges | GRAPH_ANALYSIS_MAX_EDGES | 200000 | 1～20000000 |
| max-work-bytes | GRAPH_ANALYSIS_MAX_WORK_BYTES | 256MiB | 正值且不小于max-row-bytes |
| max-result-bytes | GRAPH_ANALYSIS_MAX_RESULT_BYTES | 64MiB | 不小于max-row-bytes、不大于max-disk-bytes |
| max-disk-bytes | GRAPH_ANALYSIS_MAX_DISK_BYTES | 1GiB | 须大于 `(workers + 1) × 4 MiB` 且不大于1TiB，包含临时/状态/结果/删除凭据 |
| max-row-bytes | GRAPH_ANALYSIS_MAX_ROW_BYTES | 512KiB | 256字节～8MiB；结果物理页仍受2MiB护栏 |
| timeout-ms | GRAPH_ANALYSIS_TIMEOUT_MS | 300000毫秒 | 100～3600000 |
| sql-timeout-seconds | GRAPH_ANALYSIS_SQL_TIMEOUT_SECONDS | 30秒 | 1～3600 |
| retention-ms | GRAPH_ANALYSIS_RETENTION_MS | 86400000毫秒 | 1000～2592000000 |
| shutdown-ms | GRAPH_ANALYSIS_SHUTDOWN_MS | 30000毫秒 | 100～120000 |
| page-rows | GRAPH_ANALYSIS_PAGE_ROWS | 1000 | 1～1000，宽行会自动减少每物理页行数 |

工作集是保守估算，不是JVM堆精确上限；磁盘额度统计文件内容字节，不代表文件系统块占用；独立线程/连接池也不隔离Doris自身CPU、IO和扫描竞争。首次接收作业和写入结果页时，额外保留每运行线程及一份记录的4MiB余量，避免结果写满后无法保存失败/取消终态；调低磁盘额度须给这部分留空间。固定格式护栏为单记录4MiB、单页2MiB、每作业最多16384页；超过护栏失败，不截断。更大输入、并发与生产SLO需按目标环境单独验收。

节点目录内的文件及目录总数上限为 211,072，含根目录、锁、格式标记、作业目录、状态、结果页、删除凭据和临时文件。新建作业和写结果页须留出原子替换或删除的临时位置。触发 `DIRECTORY_ENTRIES` 时应先检查保留作业数和分页设置，适当增加 `page-rows` 可减少后续文件数量。删除凭据保障旧请求不能重放，不能手工清除来腾出名额。

排队作业离队后，如果结果清理或终态写入失败，节点暂停接收新作业。恢复维护会检查原记录，仍未写入终态的作业标记为 `INTERRUPTED`，不会重新执行。处理存储异常后应按原 UUID 查询，不能把取消请求当作已取消的证据。

设计及复现方法见[3D架构](../architecture/asynchronous-wcc.md)和[专项验收](../testing/asynchronous-wcc.md)。
