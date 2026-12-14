# 已知问题与验收限制

功能回归通过不能自动关闭尚未定位的偶发故障。以下问题保留稳定标识，便于关联测试和后续现场证据。

## ENV-001：FE 进程重启与主从切换验收暂停

已有验收环境为单FE/单BE，缺少可切换的第二个FE。当前不停止、重启或新增共享Doris实例。连接代理的断连/丢包证据不能替代FE进程退出或真实选主。

恢复条件为可中断的专用环境；主从切换还需具备实际选主能力的多FE拓扑，并明确JDBC连接入口与故障切换策略。未执行的用例不计为通过，也不将环境不足计为组件失败。

## ENV-002：主机休眠期间的Hikari调度警告

本机曾在休眠唤醒后观察到Hikari调度间隔警告。该警告本身不能证明连接池耗尽或连接泄漏，也不能单独排除GC、调度和其他停顿。

本地验收可通过命令作用域的`caffeinate -i`防止空闲休眠，不修改系统电源设置。再次发生时应关联服务日志、GC/JFR、线程栈、单调/墙钟耗时与系统休眠记录，不通过扩大连接池掩盖未知原因。

## DEV-001：持续负载与跨主机生产演练暂缓

持续负载、FE切换和跨主机生产演练保持暂停。现有工具和验收方案保留，具备专用环境并明确恢复范围后再执行；当前阶段可独立开展功能、连接复用、资源回收和隔离连接故障验证。

## VAL-001：组合路径偶发HTTP客户端超时

多段变长、零跳中间段及异构遍历用例曾触发原15秒HTTP等待期限。原期限复验通过，但未捕获失败发生时的完整服务/JDBC/Doris现场，根因未确定。

复现入口：配置Doris测试环境后运行：

```sh
mvn -o '-Dtest=GraphServerTest#query_mixedFrontier*+query_multipleVariableSegments*,HeterogeneousTraversalTest#query_heterogeneousExpansion*' test
```

## VAL-002：映射发布阶段偶发504

`HeterogeneousTraversalTest.query_shortestBudgets_failWithoutPartialPathsAndRecover`曾在发布映射时收到`QUERY_TIMEOUT`，尚未进入最短路径预算查询。原期限复验通过，不能据此关闭问题。

后续应采集发布元数据校验的具体阶段、脱敏SQLState/错误码、线程栈和Doris当前查询。Cypher执行摘要不能证明发布元数据读取没有阻塞。

## VAL-003：发布准备偶发HTTP客户端超时

`DraftReviewDorisTest.review_partialPreviewTypeValidationAndPublicationKeepFrozenAndPublishedStateSeparate`曾在发布准备请求触发客户端超时。尚不能归因于文件同步、HTTP、Doris或宿主机。

再次发生时应采集准备发布的文件读/写/同步阶段、服务线程和在途请求，保持原期限，不增加产品自动重试。

## VAL-004：服务关闭时在途HTTP取消偶发超过期限

`HttpExecutionsDorisTest.contextClosing_cancelsTrackedHttpBeforeGracefulShutdownWait`曾超过原3秒取消确认断言。取消监听器已增加最高优先级，并补充确定性顺序测试；这证明顺序合同已经加强，不能证明原超时根因已确定。

用例保留原期限，超时时输出账本状态并采集虚拟线程栈，再核对关闭阶段、JDBC取消、连接回收和Doris扫描。

## VAL-005：无标签Frontier查询阶段偶发504

`HeterogeneousTraversalTest.query_unlabeledFrontier_matchesTypedOracleCountsAndEmptyEdgeDomain`曾在三方向全标签遍历收到`QUERY_TIMEOUT`。已进入执行阶段的摘要不足以区分源端、JDBC、服务计算或宿主机等待。

```sh
mvn -o '-Dtest=HeterogeneousTraversalTest#query_unlabeledFrontier_matchesTypedOracleCountsAndEmptyEdgeDomain' test
```

再次发生时应在进程存活期间采集当前SQL、超时/取消来源、线程栈及Doris在途查询。上述VAL问题均未通过扩大期限、关闭断言或自动重试处理；成功复验不作为根因解决的证明。
