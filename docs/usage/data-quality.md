# 显式数据质量检查

更新日期：2026-12-10。通过 `POST /graphs/{graph}/quality/check` 对指定发布版本引用的 Doris 表/视图执行只读检查。发布映射仍只检查结构、表列和端点类型，不隐式扫描业务数据；质量检查不修改数据、不重新发布映射，也不自动阻止后续查询。

质量检查与其他业务 REST 共用 [HTTP 认证](http-authentication.md)。启用服务账号后，示例 curl 同样需要 `--user "$GRAPH_HTTP_USER:$GRAPH_HTTP_PASSWORD"`；未认证请求在读取业务请求体和映射之前返回 401。

## 请求范围与预算

```json
{
  "vertices": ["person"],
  "edges": ["knows"],
  "checks": ["NULL_ID", "DUPLICATE_ID", "DANGLING_SOURCE", "DANGLING_TARGET"],
  "timeoutMs": 5000,
  "maxExamples": 5,
  "maxChecks": 128
}
```

请求体必须是 JSON 对象，`{}` 使用默认选项。vertices/edges 省略或为 null 时选择当前图全部该类标签，空列表表示不检查该类元素；标签必须已定义，各类标签列表最多 256 项，重复标签不重复扫描。checks 省略或为 null 时选择全部适用规则，显式空规则列表无效。身份子集规则只适用于被选择的身份子标签，依赖的主标签和边端点表仍会被关联读取。

```sh
curl -X POST http://127.0.0.1:8080/graphs/modern/quality/check \
  -H 'Content-Type: application/json' \
  --data '{"vertices":[],"edges":["knows"],"checks":["DANGLING_SOURCE","DANGLING_TARGET"],"maxExamples":5}'
```

| 选项 | 默认值 | 约束与含义 |
|---|---|---|
| timeoutMs | 5000 | 100～60000 毫秒，服务层范围规划、借连接和 SQL 执行共用累计预算 |
| maxExamples | 5 | 每项检查保留 0～20 个问题样例；0 仅获取完整计数 |
| maxChecks | 128 | 1～512 项；每个标签与适用规则组成一项，超出后拒绝整个请求，不静默略过尾部规则 |

预算参数必须是 JSON 整数，不接受字符串、小数或布尔值；规则使用枚举名称，不接受数字序号。范围与计划检查项数量在借连接前校验。诊断与 REST/Bolt 普通查询共用 `graph.max-concurrent-queries` 执行额度，超额立即返回繁忙响应。

质量诊断不计入 Cypher 查询计数、inflight 和慢查询日志；当前通过报告耗时、失败规则日志和 Hikari/JVM 指标观察，尚无专门的质量检查指标。此已发布映射接口不持久化报告；[草稿检查接口](draft-review.md)另按冻结模型保存最近一份质量报告，含范围、计数和问题 ID 样例，并非时序历史。

该接口需要执行完整计数，标签范围、检查项数、执行时间和结果负载是现有预算；**没有扫描行数或扫描字节的硬上限**。大表可按标签和规则拆分调用，或映射到明确限定范围的 Doris 视图。maxExamples 只限制样例，不能降低完整计数的扫描成本。

## 检查规则

| 规则 | 对象 | violations 单位 | 判定 |
|---|---|---|---|
| NULL_ID | 点、边 | ROWS | ID 任一分量为 SQL NULL 的行数 |
| DUPLICATE_ID | 点、边 | IDS | 全部分量非空的完整 ID 中出现至少两次的键组数量；样例附 occurrences，表示该键的总出现次数 |
| DANGLING_SOURCE | 边 | ROWS | src 为 NULL 或在边声明的 from 顶点映射中不存在的边行数 |
| DANGLING_TARGET | 边 | ROWS | dst 为 NULL 或在边声明的 to 顶点映射中不存在的边行数 |
| IDENTITY_SUBSET | 身份子标签顶点 | ROWS | 子标签的非空 ID 在其主标签映射中不存在的源行数 |

悬空及子集判断使用 Doris `LEFT ANTI JOIN`，不会因参照顶点 ID 重复而放大问题行数。NULL 子标签 ID 归入 NULL_ID，重复键检查不包含 NULL；同一边可以同时命中空 ID、悬空源端和悬空目标端，不能将各规则计数简单相加为不合格边总数。

## 响应与未完成状态

以下只说明响应形状，不是性能测量：

```json
{
  "version": 1,
  "complete": true,
  "valid": false,
  "plannedChecks": 1,
  "completedChecks": 1,
  "elapsedMs": 24,
  "checks": [{
    "target": "VERTEX",
    "label": "person",
    "rule": "DUPLICATE_ID",
    "status": "FAILED",
    "violations": 2,
    "unit": "IDS",
    "examples": [{"id": "9223372036854775808", "occurrences": 3}],
    "examplesTruncated": true,
    "errorCode": null
  }]
}
```

每项检查通过一条 SQL 返回完整计数及有界样例，样例没有稳定顺序。单键 ID、source、target 在样例中以精确字符串或 null 表示；复合键为按映射顺序排列的分量数组，保留每个实际 null，数值仍为精确字符串。occurrences 为整数；其他 JDBC ID 类型用于诊断展示，二进制键为 Base64。该诊断展示不扩展图查询的 ID 类型合同。maxExamples 为 0 且存在问题时，examples 为空、examplesTruncated=true，但 violations 仍是完整计数。不同检查之间没有跨 SQL 快照，也不能用质量报告为后续查询提供一致性承诺。

| status | 含义 | violations |
|---|---|---|
| PASSED | 该项完成且无问题 | 0 |
| FAILED | 该项完成且发现问题 | 大于 0 的完整计数 |
| TIMED_OUT | 该项 SQL 超时或完成时已超出总预算 | null |
| ERROR | 该项 SQL 执行或计数结果失败 | null |
| NOT_RUN | 因时间预算或前项错误未执行 | null |

任一项未完成时 complete=false、valid=null；只有 complete=true 且 valid=true 才表示**所选范围与规则**全部通过。发现数据问题的完整报告返回 HTTP 200、valid=false。逐项 SQL 失败仍返回 HTTP 200 的不完整报告，并保留 QUERY_TIMEOUT/DORIS_ERROR 等错误码及全部未执行项，不包含源 SQL 或数据库错误原文。

累计预算在每项 SQL 前后检查，并换算为 JDBC 整秒查询期限。借连接、网络读取和取消操作还受连接池及 JDBC 网络超时约束，因此 timeoutMs 不是严格的 HTTP 返回时限，也不包含读取请求体和映射文件的时间。失败时停止提交后续 SQL，语句及结果集关闭后归还连接和公共执行额度。

无效 JSON 返回 400 INVALID_JSON；无效范围、预算或超出 maxChecks 返回 400 INVALID_QUALITY_CHECK；未发布的图返回 404；繁忙返回 503 QUERY_BUSY；借连接失败沿用 Doris 502/504 响应。单样例及检查元信息受 512 KiB 行负载估算限制，报告累积估算受 8 MiB 限制，超限整体返回 422 RESULT_LIMIT；这些估算不是 JDBC 单字段或 JVM 总内存上限。

## 验证入口

`DataQualityTest` 覆盖范围/规则/预算、完整计数、有界样例、空 ID、精确 LARGEINT 字符串、SQL 失败、预算过期、取消和跨检查负载限制。服务/API 用例覆盖借连接前拒绝、公共并发额度及失败释放、输入类型、默认值、不完整报告和错误码。

`DataQualityDorisTest` 在随机库使用允许空键和重复键的 Doris Duplicate Key 表，检查点/边重复与空键、双端悬空、身份子集、精确计数与样例截断；修复测试库数据后重新检查，确认报告转为通过且映射版本及文件不变，并验证普通查询和连接回收。仅运行本批必要验证，不恢复持续负载或 FE 演练。

复合键的 NULL/重复/悬空/身份子集检查按完整原生分量执行，`CompositeKeyDorisTest` 另覆盖部分空键、同号不同键和复合诊断样例，见[复合键合同](composite-keys.md)。
