# HTTP执行标识、停止请求与取消确认

更新日期：2026-12-12。工作台Query UI、保存查询、绑定卡片、候选试跑与独立卡片查询已接入预留执行标识和服务端状态。沿用同步结果响应，不新增后台任务结果缓存。既有不携带执行头的REST调用继续使用原合同，Neo4j Bolt仍使用原RESET/断连取消链路。

## 先预留，再执行

客户端先生成小写UUID，向 `/workbench/api/graphs/{graph}/executions/{id}` 发出PUT，正文为 `{ "path": "/graphs/{graph}/query" }`。path必须是本图精确的只读执行路径，最多512字符；预留正文最多4 KiB。不接受SQL、完整URL、查询串、发布、质量扫描或任意管理路径。

允许绑定：

```text
/graphs/{graph}/query
/workbench/api/graphs/{graph}/queries/{queryId}/execute
/workbench/api/graphs/{graph}/dashboards/{boardId}/cards/{cardId}/execute
/workbench/api/graphs/{graph}/dashboards/{boardId}/cards/{cardId}/upgrade/trial
/workbench/api/graphs/{graph}/exploration/vertex
/workbench/api/graphs/{graph}/exploration/neighbors
/workbench/api/graphs/{graph}/exploration/path
```

boardId为default或小写UUID，其他标识遵循现有合同。成功预留返回instanceId、id、graph、path、state和观察时间字段；尚未运行时state=RESERVED。执行仍调用原POST接口和请求体，增加 `X-Ontograph-Execution-Id`。工作台还发送预留响应的 `X-Ontograph-Execution-Instance`，服务实例变化时拒绝执行/取消，避免作用于重启后不同实例的同名记录。

预留相同图、主体、路径和UUID可回读原状态，不能将已取消、完成、失败或过期标识重新置为可执行。同一标识最多进入一次RUNNING，并发或重复执行返回409 EXECUTION_CONFLICT。执行标识不是查询内容幂等键，不允许因网络错误自动重跑；结果丢失后先读取原状态，用户明确使用新标识执行才会再查数据。

执行头不改变原业务响应形状。成功查询返回既有Result，状态账本不保存结果、语句、参数或数据库错误原文。执行状态只描述服务端处理，SUCCEEDED不证明客户端已收到JSON，也不提供丢失结果重放。

## 状态与停止

同一路径GET读取状态；GET `.../{id}/summary`读取[单次执行摘要](query-execution-summary.md)，与状态共用主体/图/实例边界和保留期，不重跑查询；POST `.../{id}/cancel`请求停止。沿用现有HTTP认证，标识按图与当前认证主体隔离；匿名模式仍受原回环监听边界限制。没有多租户或新增账号授权体系。

| state | 含义 |
|---|---|
| RESERVED | 已预留，尚未开始 |
| RUNNING | 服务端已认领执行标识，可能正在编译、借连接、读取元数据或查询 |
| CANCEL_REQUESTED | 已请求停止，执行作用域尚未结束，不是取消确认 |
| SUCCEEDED | 服务端成功完成，迟到取消保持此状态 |
| FAILED | 服务端执行失败，保存简化错误码，不存原文 |
| CANCELLED | 预留阶段取消，或已请求取消的执行作用域结束，取消任务已退出且未记录资源关闭失败 |
| CANCEL_UNCONFIRMED | 本地执行已结束，但JDBC取消或结果集/语句/连接关闭记录了失败，不能宣称完全确认停止 |
| EXPIRED | 预留期限耗尽，尚未认领的迟到执行被拒绝 |

UNKNOWN是页面的观察状态，不是服务端把执行标记为完成。请求/状态读取失败、404、记录过期、服务重启或切换都不能推断已经取消。页面保留原UUID，提供读取状态、请求停止和明确结束本次页面恢复；未确认前不静默用新UUID重跑。结束页面恢复只是用户允许后续新执行，不改变旧查询的服务端状态。

停止预留中的执行会立即形成取消终态，之后迟到POST不能开始；预留成功响应到客户端之前点击停止，页面也会在收到预留响应后再次处理原停止意图，不发送新的数据查询。执行中的取消先置位，复用QueryCancellation异步JDBC cancel与分层Frontier取消；不在HTTP网络线程等待SQL终止。

状态只在业务方法完整退出、语句/结果集关闭、取消任务等待结束及连接作用域关闭后转为终态。资源关闭失败会记录为取消未完全确认；不能只看SQLException带取消信号就宣称归池成功。借连接或编译阶段可能没有活跃Statement，停止仍需等待阶段结束，受原输入、池等待、SQL及网络期限约束。

CANCELLED确认的是本服务执行作用域及已知资源关闭结果，不是跨网络环境对Doris全部内部任务的形式证明。真实测试另用SHOW FULL PROCESSLIST确认指定扫描消失和Hikari连接归还；不能将该小规模结果推广为所有故障模型。取消失败/关闭失败时不会隐瞒为干净取消，也不会绕过连接池的原故障回收逻辑。

取消后的原数据请求通常返回409 QUERY_CANCELLED；状态读取仍是确认依据。原Doris超时、失败和查询预算合同保留。没有执行标识的原REST调用不能通过该端点取消，既有SQLState 57014超时映射不扩大为所有已跟踪状态。

## 页面行为

查询执行显示原UUID与停止/状态按钮，停止不使用fetch abort代替服务端取消。保存查询的预检查和候选定义检查仍是独立短请求；真正execute的元数据检查和最终查询共用同一个取消上下文。停止后保留编辑与参数，重试由用户明确发起。

2026-12-12补充：同一执行的状态响应核对UUID、图、路径及实例，按请求序号和合法进展归并。已确认终态不会被迟到的RUNNING、RESERVED或读取错误覆盖；失败观察附加说明并保留已有终态证据。较新的读取失败形成UNKNOWN后，较旧的非终态响应也不能掩盖该恢复提示。

工作台普通/执行传输默认75秒，预留、执行状态读取和取消各自10秒，期限包含响应正文读取。到期只结束浏览器等待，保留原标识并核实状态，不自动重新执行、不改变服务端预算。取消/失败/过期终态已经确认时，页面可结束悬挂的数据响应；成功终态仍保留接收结果的机会，用户也可明确结束等待。UNKNOWN或成功但响应仍悬挂时，允许用户显式结束页面恢复；这一操作不表示向服务端发出了取消，更不能冒充取消已确认。传输失败与服务端终态分别记录，后续新查询始终使用新UUID。

整板停止会停止提交后续卡片，并向已预留/执行中的卡片分别发停止请求。卡片独立显示状态，不能把整板停止等同于所有SQL已经终止。旧跨图独立卡片使用其真实目标图预留，避免错误取消当前图的其他执行。尚未提交的卡片标为未运行。

HTTP成功结果、失败响应与账本状态分别处理。成功响应丢失且状态为SUCCEEDED时提示服务端完成但结果未收到，不造出空结果或自动重查。状态也不可读时显示未知。页面离开、切图或组件卸载会尽力向未结束标识发取消；关闭浏览器、断网、清除凭据或进程退出时不保证这类尽力请求送达，不能显示为已取消。客户端停止后最多观察20轮，每轮请求期限10秒，轮间等待500毫秒；终态或读取失败会提前停止。约10秒只是轮间等待总量，不包含请求耗时。仍未结束时保留原标识供手动回读，不提高服务器查询期限。

## 有界账本与生命周期

配置项：

| 配置 | 默认值 | 范围 |
|---|---|---|
| graph.http.executions.max-tracked / GRAPH_HTTP_EXECUTIONS_MAX_TRACKED | 1024 | 1～65536，预留、活跃及保留终态总数 |
| reservation-timeout-ms / GRAPH_HTTP_EXECUTIONS_RESERVATION_TIMEOUT_MS | 30000 | 100～300000毫秒 |
| retention-ms / GRAPH_HTTP_EXECUTIONS_RETENTION_MS | 120000 | 1000～3600000毫秒，终态保留时间 |

账本满返回503 EXECUTION_REGISTRY_FULL，不驱逐活跃执行，也不越过公共Doris执行额度。预留和终态在访问时按单调时钟清理；RUNNING/CANCEL_REQUESTED不因TTL被删除。状态与有界数值诊断只在单个服务进程内存中，重启后丢失，instanceId随实例变化。无跨主机状态协调、持久化历史、结果缓存、自动重试或后台重放。

预留完成后超过reservation-timeout尚未认领则EXPIRED；保留期后GET返回404 EXECUTION_NOT_FOUND，含义为未知/过期。跨图/主体访问也返回不存在，防止通过标识探测其他请求。路径/标识头不合法返回400，标识冲突409，实例变化409 EXECUTION_INSTANCE_CHANGED，停机时不接收新预留/认领。

容器关闭事件以最高监听优先级先置位取消，避免其他关闭监听器开始等待在途HTTP后才取消；仅响应持有本地账本bean的上下文，管理子上下文关闭不停止主实例账本。销毁回调再次执行也保持幂等。该账本不代替既有Bolt生命周期、SQL预算或Hikari网络期限。

## 验证入口

```sh
mvn -Dtest=HttpExecutionsTest,HttpExecutionsDorisTest,QueryCancellationTest,QueryCancellationDorisTest,GraphControllerValidationTest,DashboardBindingsTest,DashboardBindingsDorisTest,QueryAssetsDorisTest,HttpSecurityTest,MappingStoreTest,DraftInspectionTest test
cd frontend
npm test
npm run test:http-cancel
npm run test:execution-recovery
npm run test:query-assets
npm run test:dashboards
npm run test:result-export
npm run test:e2e
```

测试环境沿用[工作台验收](workbench.md)。真实Doris使用带扫描源的SLEEP视图，观察执行后取消，确认扫描消失、Hikari连接归还及再次查询；不用纯常量SLEEP替代扫描取消，不通过放宽期限使测试通过。浏览器覆盖停止、迟到预留响应、成功后的迟到取消、丢失成功响应及状态不可读，不自动重跑。范围是定向语义/生命周期验证，持续负载及FE故障验收保持暂停，已有VAL问题继续跟踪。
