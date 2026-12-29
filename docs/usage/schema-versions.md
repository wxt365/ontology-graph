# 映射历史、条件发布与回滚

更新日期：2026-12-10。适用于当前本地状态目录，不引入业务数据写入或 Doris 新实例。

工作台支持只读[双版本映射与模型差异](model-comparison.md)，不改变版本，多库模式会重新核权；历史恢复与重新发布继续使用既有校验和版本前提。

## 接口合同

以下路由以 `/graphs/{graph}` 为前缀，沿用业务 HTTP 的 Basic 认证、JSON 严格校验和默认 1 MiB 的[请求体上限](resource-budgets.md#查询与传输预算)。

| 方法和路径 | 用途 | 参数 |
|---|---|---|
| `PUT /schema` | 校验并发布新映射，响应仍为 `{version,schema}` | 必须提供 `expectedVersion` |
| `GET /schema` | 读取当前提交的完整映射 | 无 |
| `GET /schema/versions` | 倒序读取历史版本摘要 | `limit` 默认 20、范围 1～100；可选排他游标 `beforeVersion` |
| `GET /schema/versions/{version}` | 读取指定已提交版本的完整映射 | 正整数版本号 |
| `POST /schema/rollback` | 重新校验历史映射并发布为新版本 | JSON 正整数 `version` 和 `expectedVersion`，均必填 |

版本参数为有符号 64 位范围内的非负/正整数；回滚 JSON 不接受数值字符串、小数或布尔值。无效分页或路径版本返回 `400 INVALID_SCHEMA_VERSION`，无效回滚请求或不再满足 Doris 合同的历史映射返回 `400 INVALID_SCHEMA_ROLLBACK`。发布参数错误沿用 `400 INVALID_SCHEMA`。

`expectedVersion=0` 表示图必须尚未发布，正整数表示当前版本必须等于该值。发布必须指定该参数。编辑器应携带读取时的版本，避免覆盖他人修改。回滚必须携带 `expectedVersion`。版本前提在借连接前预检，并在持写锁后再次校验；预检不作为并发正确性依据。

```sh
# 首次创建；若图已存在则返回 409。
curl -X PUT 'http://127.0.0.1:8080/graphs/modern/schema?expectedVersion=0' \
  -H 'Content-Type: application/json' --data-binary @examples/modern/schema.json

curl 'http://127.0.0.1:8080/graphs/modern/schema/versions?limit=20'
curl 'http://127.0.0.1:8080/graphs/modern/schema/versions/1'

# 假设当前版本为 2，恢复版本 1 的定义，成功后新版本为 3。
curl -X POST 'http://127.0.0.1:8080/graphs/modern/schema/rollback' \
  -H 'Content-Type: application/json' --data '{"version":1,"expectedVersion":2}'
```

启用 HTTP 服务账号时，在上述 curl 中添加 `--user "$GRAPH_HTTP_USER:$GRAPH_HTTP_PASSWORD"`。

历史摘要响应示例：

```json
{
  "currentVersion": 3,
  "versions": [{"version":3,"current":true},{"version":2,"current":false}],
  "nextBeforeVersion": 2
}
```

下一页使用 `beforeVersion=2`，只返回小于 2 的版本；`nextBeforeVersion=null` 表示没有下一页。`currentVersion` 是本次读取观察到的提交点，不是整个分页会话的快照。并发新增版本不会使排他游标重复返回已读版本。摘要不包含完整 Schema，实际读取和校验的历史映射不超过本页数量。

## 回滚行为与查询快照

回滚始终递增版本号。例如当前为 7，恢复版本 3 后得到版本 8，其 Schema 与版本 3 相同；版本 3 和版本 7 保持不变。恢复当前版本本身也会发布新版本。接口恢复的是映射定义，不恢复 Doris 数据或表结构。

历史版本号列表仅检查元数据。启用[多库](doris-multi-database.md)后，读取完整历史会重新检查原来源读权。回滚重新执行表/视图/列存在性、身份键白名单和逐分量端点类型校验；历史表已删除、列已变更或类型已不兼容时拒绝切换。回滚不会隐式扫描 ID 唯一性或悬空边，相关规则仍通过[数据质量接口](data-quality.md)显式检查。

REST 与 Bolt 的查询在取得映射时固定不可变快照，执行和响应版本来自该快照；已经缓冲的 Bolt 结果可在映射切换后继续读取，新查询重新读取当前版本。这不是 Doris 数据的跨 SQL 快照，也不是支持固定历史版本执行的对外查询参数。

发布及回滚与普通查询、质量检查共享 `graph.max-concurrent-queries` 和 Hikari 连接池，额度满时返回 `503 QUERY_BUSY`。历史读取不借用 Doris 连接；版本冲突、参数无效和不存在的回滚目标在借连接前拒绝。元数据 SQL 沿用每条 5 秒的 JDBC 期限，当前没有整次发布的独立总时限或专用发布指标。

## 本地持久化与提交边界

状态目录布局：

```text
GRAPH_STATE_DIR/
  modern.json                    # 当前完整映射，唯一提交点
  .metadata.lock                 # 写锁文件，进程退出后 OS 释放锁
  .history/modern/1.json          # 已提交版本快照
  .history/modern/2.json
```

写入顺序为：

1. 取得同目录的 JVM 内互斥锁和 OS 文件锁，读取当前版本，再次检查版本前提。
2. 校验新/恢复后的 Schema 和当前 Doris 元数据，确认版本与文件大小合法。
3. 如旧部署尚无历史文件，先归档其当前版本；写入新版本历史快照。
4. 文件内容刷新后，以同目录原子 rename 替换当前文件，并刷新目录项。当前文件替换后才视为新版本生效。

历史及当前文件各自最多 4 MiB。临时文件与目标位于同一目录；不支持原子替换或目录刷新的文件系统会返回 IO 错误，不降级成非原子覆盖。已提交历史不可覆盖；发现同版本历史与当前文件不一致时拒绝下一次提交，保留异常证据。

新版本历史已经写入但当前文件未替换时，该历史属于未提交文件；历史列表、历史读取和回滚均不会公开它。下一次持锁发布可以替换这个未来文件。当前读取无需等待写锁，只会取得完整旧文件或完整新文件。

结构、Doris 元数据或版本前提失败不会推进提交点。磁盘故障或响应丢失可能发生在提交点替换之后，因此 `500 IO_ERROR` 或调用超时不能单独证明没有提交。此时先 `GET /schema` 确认实际版本；不要去掉 `expectedVersion` 盲目重发。旧版本前提会在已经成功提交时返回冲突，避免重复发布。

旧部署只有 `{graph}.json` 时，该当前版本可直接读取、出现在历史列表并被回滚；下一次成功发布会归档它。升级前已经覆盖且未保存的更早版本无法恢复，不会伪造连续历史。当前不自动清理已提交历史，也不提供删除或保留期接口；需按实际发布频率规划持久卷容量。历史列表遍历目录选页，内存只保留至多 `limit+1` 个版本号，随后校验当前页。

已有[冻结快照的保留评估工具](metadata-retention.md)，可核对数量窗口及已知引用保护；它只列出待审查候选，不改变本节历史读取、回滚或删除合同。

文件锁仅协调多个进程共享同一受支持的本地目录；已验证两个服务读取同目录新版本，以及其他 JVM 持锁/被终止后的锁释放。该证据不等于跨主机分布式元数据协调、NFS 锁语义或 Kubernetes 滚动发布验收。目录和历史文件需要一起保留，不能仅复制当前文件就承诺完整历史。

历史记录当前仅包含版本与 Schema，不包含操作者、提交说明、时间或审批审计。查询仍只支持 Doris，接口没有新增多租户或多账号授权。

## 错误和验证

| 状态 | 错误码 | 含义 |
|---|---|---|
| 404 | `GRAPH_NOT_FOUND` | 图尚未发布 |
| 404 | `VERSION_NOT_FOUND` | 版本未提交、不存在或升级前未保留 |
| 409 | `VERSION_CONFLICT` | 当前版本与前提不匹配，应重读后处理冲突 |
| 503 | `SCHEMA_BUSY` | 其他本地进程/线程正在写入映射，不等待长期写锁 |
| 500 | `IO_ERROR` | 文件损坏、历史不一致、读写/刷新失败；重读当前版本判断提交结果 |
| 502/504 | `DORIS_ERROR` / `QUERY_TIMEOUT` | 当前 Doris 元数据校验失败或超时 |

`MappingVersionsTest` 使用真实临时文件和独立 JVM，验证递增/回滚、游标、旧文件兼容、提交前中断遗留文件、提交后响应失败、损坏文件拒绝、溢出、并发读写、外部进程持锁及强制结束后的释放。服务/API/认证用例验证严格输入、状态码、历史读取不借连接、公共额度及异常释放。

`MappingVersionsDorisTest` 使用自动清理的随机库，验证 REST/Bolt 旧结果读取与新查询、重启后回滚、Doris 视图删除或键类型改变时拒绝回滚、恢复视图后成功，以及两个服务共享本地目录时只允许一个条件发布成功。未执行断电或存储设备故障验证，不替代持续负载和 FE 故障验收。


工作台另有[不可变模型修订与发布恢复](model-publications.md)：使用发布唯一标识，使映射版本和模型修订关联随同一次提交持久化，支持当前版本前进后的原请求幂等重试。该行为不改变本文普通条件发布的原请求与响应。
