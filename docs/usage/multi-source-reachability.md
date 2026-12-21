# 多起点影响范围

通过同一图的一组起点，查询最大跳数内所有可达顶点、距最近起点的最少跳数及一个稳定来源。使用独立只读过程：

```cypher
CALL algo.reachability($options)
```

过程名不区分大小写，参数名区分大小写。只接受一个命名参数，可带一个结尾分号；不接受内联对象、额外参数、多语句、任意过程或组合MATCH、YIELD、RETURN、WHERE、LIMIT。这是本组件的过程，不是PuppyGraph兼容过程或通用算法插件接口。

## 请求与结果

REST使用`POST /graphs/{graph}/query`，请求示例中的身份必须替换为该图查询或定位接口实际返回的elementId：

```json
{
  "cypher": "CALL algo.reachability($options)",
  "parameters": {
    "options": {
      "mappingVersion": 1,
      "sources": [
        {"elementId": "第一个实际节点身份"},
        {"elementId": "第二个实际节点身份", "label": "所选标签"}
      ],
      "direction": "OUT",
      "relationshipTypes": ["DEPENDS_ON"],
      "maxHops": 3
    }
  }
}
```

| 参数 | 约定 |
| --- | --- |
| `mappingVersion` | 必填正整数，匹配入口本次取得的已发布映射，不在执行中切换到新映射 |
| `sources` | 必填非空数组，去重前检查数量；每项只接受`elementId`和可选`label` |
| `elementId` | 本图规范顶点身份，保留主身份标签与完整原生键；不接受业务显示名称 |
| `label` | 起点的可选主/子标签，必须属于同一身份域且起点确实是该标签成员 |
| `direction` | 必填`OUT`、`IN`或`BOTH`，不接受小写或数字枚举 |
| `relationshipTypes` | 可省略或空数组表示全部映射边，最多32种；未知或重复类型拒绝 |
| `maxHops` | 必填0～2147483647的整数，0只返回起点；不是放宽资源预算的依据 |

拒绝未知字段、null、浮点代替整数及错误结构。相同身份重复输入仍须验证每项标签成员资格，随后去重；任一起点不存在或来源身份重复时整条失败。不同主身份标签下相同业务ID不合并。

REST成功返回原有`version/columns/rows/truncated`外形。`columns`固定为：

| 列 | 类型 | 含义 |
| --- | --- | --- |
| `elementId` | 字符串 | 可达顶点的规范身份 |
| `distance` | 64位整数 | 距最近起点的最少跳数 |
| `sourceElementId` | 字符串 | 选中的一个最近起点 |

起点也返回，距离0、来源自身。相同距离存在多个最近起点时，按规范起点elementId的Java `String.compareTo`选择最小者，与起点输入顺序、边顺序、批次顺序和Doris排序规则无关。输出按distance升序、elementId同一比较规则升序；平行边、自环和循环不重复输出身份。只返回一个最近来源，不表示全部影响来源，也不自动认定业务影响已经发生。

Bolt通过Neo4j驱动指定同一database，以自动提交RUN传入同一个options对象，例如：

```java
try (var session = driver.session(SessionConfig.forDatabase("example"))) {
    var options = Map.of(
        "mappingVersion", 1L,
        "sources", List.of(Map.of("elementId", actualElementId)),
        "direction", "OUT",
        "maxHops", 3L);
    var rows = session.run("CALL algo.reachability($options)", Map.of("options", options)).list();
}
```

Bolt返回相同列序与标量类型；成功没有截断通知，不额外伪造REST的version/truncated字段。支持现有部分PULL、DISCARD、RESET与断连处理；不提供显式事务或驱动重试保证。REST执行标识、取消和摘要继续使用[现有执行账本](http-executions.md)。

## 配置与失败

以下配置修改后重启生效；默认值是初始保护值，不是生产容量结论：

| 配置 | 环境变量 | 默认值 | 允许范围 |
| --- | --- | ---: | --- |
| `graph.reachability.max-sources` | `GRAPH_REACHABILITY_MAX_SOURCES` | 128 | 1～1000 |
| `graph.reachability.max-visited` | `GRAPH_REACHABILITY_MAX_VISITED` | 100000 | 1～1000000 |
| `graph.reachability.max-neighbors` | `GRAPH_REACHABILITY_MAX_NEIGHBORS` | 100000 | 1～1000000 |
| `graph.reachability.batch-size` | `GRAPH_REACHABILITY_BATCH_SIZE` | 512 | 1～512 |
| `graph.reachability.timeout-ms` | `GRAPH_REACHABILITY_TIMEOUT_MS` | 5000毫秒 | 100～60000毫秒 |

max-sources按去重前检查，还受`graph.query.max-list-values`限制。relationshipTypes同样受公共列表上限限制。max-visited包括起点及本层新候选；max-neighbors是一层内跨全部关系、方向和批次实际读取的邻接对累计，不是Doris扫描行数，重复读到的对也累计。

输入、种子、visited、本层候选、SQL返回缓冲及最终结果分别估算负载并检查`graph.query.max-row-bytes/max-result-bytes`，不等于JVM堆内存硬上限。最终行数受`graph.query.max-result-rows`约束。**超限整条失败，成功结果总是完整且truncated=false**，不沿用普通MATCH前N行截断的成功语义；当前无分页或部分结果合同。

算法取得共享查询额度后创建一个总期限，覆盖过程解析、元数据、起点、分层搜索、排序及输出；不为每层或每批SQL重置。各SQL使用剩余秒数向上取整，并继续受普通SQL期限限制。准入等待、借连接和网络故障有各自期限，总期限不能解释为所有故障下的硬响应时限。查询占用一个共享额度和一条Hikari连接，沿用取消和关闭流程，不另建算法连接池。

| 条件 | REST | Bolt分类 |
| --- | --- | --- |
| 非法语法、参数、身份、筛选 | 400 `INVALID_QUERY` | `Neo.ClientError.Statement.ArgumentError` |
| 映射版本不匹配 | 409 `VERSION_CONFLICT` | `Neo.DatabaseError.Statement.ExecutionFailed` |
| 起点不存在或非所选标签成员 | 404 `ELEMENT_NOT_FOUND` | `Neo.ClientError.Statement.EntityNotFound` |
| 起点源数据身份不唯一 | 502 `DORIS_ERROR` | 原数据库执行错误通道 |
| 访问/邻接预算不足 | 422 `TRAVERSAL_LIMIT` | `Neo.DatabaseError.Statement.ExecutionFailed` |
| 状态、结果负载或行数超限 | 422 `RESULT_LIMIT` | `Neo.DatabaseError.Statement.ExecutionFailed` |
| 超时、取消、繁忙 | 原`QUERY_TIMEOUT/QUERY_CANCELLED/QUERY_BUSY` | 沿用超时、终止、暂不可用分类 |

Bolt在语句校验前还限制参数复制深度6、单容器4096项、累计16384个值、估算解码负载1 MiB，网络消息上限独立生效。普通MATCH仍只允许标量和一维列表，不因过程支持options对象而放宽。

## 一致性与工作台边界

高出度、多起点及并发的规模方法见[阶段3A容量验收](../testing/phase-3a-capacity.md)，不以最短路径SF1成绩替代本过程的容量证据。

Doris 负责原生键过滤、端点成员约束及邻接键对去重。深层单向预取或跨标签邻接查询在两端均为单列有符号整数、预算充足时，每个 JDBC 物理行最多传输 256 对键。服务核对每批数量和整数边界，仍按解包后的键对计算邻接预算，Java 按层合并最近来源。只保留请求内状态，不建立跨请求图缓存。同一连接不等于多条SQL共享快照；mappingVersion仅固定映射，源数据并发变化时不承诺某一时刻的全局图最短距离。

### 从工作台执行

1. 执行返回顶点或关系的查询，切换到“实例图”。点击“选择影响起点”，再点击节点加入或移出起点，绿色外圈表示已选；也可从节点详情加入起点。
2. 打开“多起点影响范围（N）”。可搜索并勾选画布中的节点，为单个起点添加可选标签约束，再设置OUT/IN/BOTH、最大跳数与关系类型。关系类型不选表示全部，目录按原画布的历史映射版本读取。
3. 执行后查看可达节点、最少跳数和最近起点。结果每页100行，仅对完整结果做浏览器分页，不是服务端续页；可独立加载单节点属性或导出完整结果。

算法结果是身份表，不自动向画布加载全部节点，不把最近起点与可达节点之间绘成业务边。画布候选仍受原400点上限约束，服务端起点数量及其他预算独立生效。

执行沿用预留标识、停止、状态回读和执行摘要。关闭抽屉保留本次会话；清空、恢复原查询图或移除探索批次会重置算法会话并隔离旧请求的迟到结果。修改表单不改变已有结果及导出的实际执行参数。映射版本冲突时须先重新执行原查询，不静默改用新映射重跑。

Query UI也可手写调用、编辑options JSON并查看表格；输入`CALL alg`或`CALL algo.rea`可补全固定过程。

### 保存与看板复用

成功结果中选择“打开为可保存查询”，确认后将该次实际执行的语句和参数载入查询库。后来编辑的表单不改变这个参数快照。在查询库填写名称，点击“从当前参数生成影响范围定义”，再保存；该操作生成唯一、必填的`REACHABILITY_OPTIONS`声明及完整默认值。参数名可与固定调用中的命名参数一致，不强制叫options。

执行保存修订后可“添加到看板”，固定该修订与实际参数；也支持独立CALL卡片。结果使用表格展示身份、距离及来源，不自动转成属性图。options整体覆盖默认值，不逐字段合并；只填写maxHops的局部对象会拒绝。默认值和卡片正文均持久保存起点身份，勿将不应持久化的身份放入默认值。

映射发布后必须显式更新运行参数中的`mappingVersion`再检查口径，不自动改写历史默认值。所选关系、端点、身份键或原生类型变化继续走查询资产的确认/修复流程；卡片参数可在编辑后保存，口径确认仍逐卡生效。保存只检查参数、身份结构及映射/列依赖，不读取种子或邻接；起点存在性和成员资格在每次执行时校验。

持久格式新增读取能力`reachability-assets-v1`，旧程序不兼容这一专用参数及对象卡片。使用前须升级全部读写入口和维护工具；迁移包按实际正文推导能力并要求显式确认。FILE和共享库的持久门槛可在冻结窗口分别启用，见[资产参数](query-assets.md#影响范围专用参数)及[读取能力与导入](snapshot-import-admission.md)。

执行摘要模式为`reachability`，理由为`MULTI_SOURCE_REACHABILITY`；沿用SQL调用/JDBC行数、种子/状态/层/邻接/候选计数及逐层摘要，不记录起点原文为指标标签。设计与验收门槛见[详细设计](../architecture/multi-source-reachability.md)，静态正确性夹具见[多源用例](../testing/multi-source-reachability-cases.json)。
