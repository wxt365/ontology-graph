# 运行实例读取能力与升级预检

升级前，用 `runtime-review` 对照快照和每个实例的实际响应。预检只读，不登记租约、不锁定实例，也不会阻止旧实例接收流量。通过后仍须按部署流程冻结、确认导入和切换。

## 运行实例接口

直接访问每个实例的业务端口。下面以单机默认地址为例，已启用 HTTP 认证时给 curl 加上 `-u "$GRAPH_HTTP_USER"` 并按提示输入密码。

```sh
curl -sS http://127.0.0.1:8080/runtime/capabilities
```

`GET /runtime/capabilities` 沿用业务 HTTP 认证，未配置账号时只允许回环监听。接口不访问 Doris、元数据库或成员表，返回 `Cache-Control: no-store`。

| 字段 | 含义 |
|---|---|
| format | 默认 1，指定 `?format=2` 返回 2 |
| instanceId | 与HTTP执行、游标和集群登记相同的启动代次；重启会变化 |
| clustered、node | 是否启用集群及本节点配置名称；单节点模式node为null |
| configuredNodes | 本程序配置的集群节点名称集合，单节点模式为空；不公开地址或连接配置 |
| state | 本地准入状态，可能为STARTING、READY、DRAINING、UNAVAILABLE或STOPPING |
| readerCapabilities | 该实例能读取的元数据格式，见下表 |

接口在排空时仍直达本进程，不按执行标识转发，也不为探测恢复接流。返回200仅表示能力描述可读取；state不是独立Doris健康检查，也不证明此进程指向正确的数据状态。

指定 `?format=2` 时增加 `mappingCapabilities`，包含 `qualifiedTable`、`crossDatabase`、`crossCatalog`。平台还要确认实际启用开关、允许范围及[连接器边界](doris-multi-database.md)。旧实例可能忽略请求参数，必须核实响应格式。

## 读取能力对照

| `readerCapabilities` 中的能力 | 哪些快照内容会要求它 |
| --- | --- |
| `query-history-expiration-v1` | [查询修订到期凭据](query-history-expiration.md) |
| `reachability-assets-v1` | [影响范围](multi-source-reachability.md)专用查询资产或带专用参数的看板卡片 |
| `local-graph-analysis-assets-v1` | [共同邻居、Jaccard 或依赖判环](local-graph-analysis.md)的专用资产或卡片 |
| `qualified-source-v1` | 映射、历史、草稿或冻结模型包含显式 Catalog 与数据库 |
| `weighted-path-assets-v1` | [加权最短路径](weighted-shortest-path.md)的专用资产或卡片 |

临时执行查询不会给快照增加读取要求。实际导入所需的能力以 `import-review` 从快照正文推导的 `requiredCapabilities` 为准。是否要求所有读者都支持某项能力，由部署方在冻结期间分别设置 [FILE 门槛](file-reader-floor.md)或[共享库门槛](metadata-reader-floor.md)。[WCC 作业](asynchronous-wcc.md)使用独立目录，预检不检查其作业和结果文件。

## 快照与目标清单

维护工具默认调用当前终端 `PATH` 中的 `java`，可能和服务进程使用的版本不同。以下命令假定 `JAVA_HOME` 已指向 JDK 21。先用 `"$JAVA_HOME/bin/java" -version` 核对版本。如果 `java -version` 已显示 Java 21，也可省略 `--java "$JAVA_HOME/bin/java"`。

如果提示 `UnsupportedClassVersionError`，并显示需要 65.0、当前只支持 61.0，说明工具实际调用了 Java 17，预检尚未执行。改用 Java 21 后重跑，注意将 `--java` 放在子命令前。

准备[冻结导出的快照](metadata-migration.md)或[离线维护](query-history-maintenance.md)生成的新包。将 `JAR` 设为新部署包路径，`BUNDLE` 设为快照目录，`TARGETS` 设为下面的清单文件路径。先做[导入审查](snapshot-import-admission.md)，记录快照摘要和所需读取能力。

```sh
python3 tools/metadata_migration.py --jar "$JAR" --java "$JAVA_HOME/bin/java" \
  import-review "$BUNDLE"
```

将目标清单保存为独立JSON文件，格式如下。示例代次须替换为各直连实例已核实的instanceId，集群名称须与节点配置一致；单节点也需要显式列出目标和预期代次。

```json
{
  "format": 1,
  "timeoutMs": 30000,
  "requestTimeoutMs": 3000,
  "nodes": [
    {
      "name": "node-a",
      "baseUrl": "http://127.0.0.1:18001",
      "expectedInstanceId": "11111111-1111-1111-1111-111111111111"
    },
    {
      "name": "node-b",
      "baseUrl": "http://127.0.0.1:18002",
      "expectedInstanceId": "22222222-2222-2222-2222-222222222222"
    }
  ]
}
```

清单最多256项，名称、根地址及预期代次分别唯一。根地址必须显式指定HTTP(S)端口，不能包含凭据、查询串或其他路径。使用各实例直连地址；通过负载均衡入口探测，不能代替对每个实例的检查。HTTP账号和密码仅由`GRAPH_PROBE_HTTP_USER`、`GRAPH_PROBE_HTTP_PASSWORD`环境变量注入，不能写入URL或清单。

```sh
python3 tools/metadata_migration.py --jar "$JAR" --java "$JAVA_HOME/bin/java" \
  runtime-review "$BUNDLE" "$TARGETS"
```

命令只请求固定能力路径，不使用系统代理，不自动重试或跟随重定向。默认TLS证书校验保持启用。每份配置和响应最多64 KiB；单次请求预算100～10000毫秒，总网络预算1000～300000毫秒，等待覆盖完整正文而非仅响应头。预算耗尽后剩余节点不再发起请求，作为未检查项失败。离线包校验耗时不计入网络预算。

## 结果与拒绝

输出一行`METADATA_MIGRATION {JSON}`，包含报告digest及assessment。assessment绑定快照摘要、正文推导的requiredCapabilities、目标清单及期限的摘要、起止时间和每个节点的观测；报告只列出本工具识别的读取能力，不含HTTP凭据、原始地址、查询或返回的未知正文。每次实际观测包含时间，报告摘要不要求重复运行相同。

所有节点均为SUPPORTED才通过。任一项未通过时仍输出结构化报告，然后以非零退出，不能把未检查节点视为成功。

| code | 含义 |
|---|---|
| SUPPORTED | 本次代次、节点配置、可用状态及所需能力检查通过 |
| INSTANCE_CHANGED、DUPLICATE_INSTANCE | 实际代次不同于预期，或多个地址落到同一进程 |
| TOPOLOGY_MISMATCH | 集群实例的配置节点名单与本次目标名单不一致，可能遗漏节点 |
| UNSUPPORTED_CAPABILITY、STATE_NOT_READY | 缺少所需读取能力，或处于非READY/DRAINING状态 |
| HTTP_状态码 | 包括旧服务404、认证401和重定向；均不重放或跟随 |
| INVALID_RESPONSE、INVALID_CONTENT_TYPE | 响应类型、字段、格式、代次或能力列表不合法 |
| RESPONSE_TOO_LARGE、TIMEOUT、TRANSPORT_ERROR | 正文超限、请求超时或传输失败 |
| TIME_BUDGET_EXHAUSTED | 总预算耗尽，未发起该目标请求 |

失败不修改源包、用户状态、实例准入或元数据库。新代次需要重新核对目标清单，不能直接把失败报告中观察到的代次当成已批准升级。认证失败不输出响应正文或凭据。

### 加权路径快照被拒绝时

部分旧包可以保存加权路径资产，但接口漏报 `weighted-path-assets-v1`。与确实缺少读取能力的实例一样，这些实例会在预检中得到 `UNSUPPORTED_CAPABILITY`。

1. 用新包执行 `import-review`，确认快照需要这项能力。
2. 逐个直连目标实例的业务端口请求 `GET /runtime/capabilities`，检查 `readerCapabilities`。只更新维护工具无法改变运行实例的响应。
3. 对漏报或不支持的实例，按部署流程更换支持该能力的包并重启。核实新的 `instanceId`，更新清单中的 `expectedInstanceId`，再对完整清单执行 `runtime-review`。不要删减能力声明或跳过失败节点。

## 准入仍需部署流程保证

报告是时间点观测，digest用于核对内容，不是签名或授权凭据；导入/应用接口当前不接收该报告作为自动授权。预检与后续维护之间没有跨节点锁，节点可能重启、增减或恢复旧程序。configuredNodes仅是各受检程序的配置，不能发现未登记的旧程序、旁路入口、其他FILE应用或遗漏的独立部署，也不校验各实例是否连接同一元数据库。

停止不兼容旧应用和工具、完整列出所有入口、保持源冻结、核对兼容程序和正确状态、切流及解冻仍由部署方执行。[共享库事务应用](database-query-expiration.md)、[FILE前向恢复](file-query-expiration.md)和[确认导入](snapshot-import-admission.md)保留原能力声明与摘要确认，不因一次预检通过而放宽。共享库可另行显式启用[持久读取门槛](metadata-reader-floor.md)，校验启动与健康；新版集群已增加[周期门槛自查](cluster-reader-admission.md)，非集群共享库已有[周期读取准入](standalone-reader-admission.md)；旧程序的强制隔离、自动清理及生产发布验收仍未完成。

## 验证入口

```sh
mvn -o -Dtest=RuntimeCapabilitiesTest,RuntimeCapabilityRoutingTest,RuntimeCapabilityReviewTest,HttpSecurityTest,WorkAdmissionTest,ClusterLifecycleTest,MetadataMigrationTest,MetadataRetentionTest,QueryExpirationBuildTest,SnapshotImportAdmissionTest,DatabaseExpirationTest test
```

MVC测试使用实际业务认证链；网络用例只访问测试自建的随机回环HTTP服务，覆盖代次与节点名单、认证头传输、能力缺失、旧服务/重定向、正文预算、慢流及总预算。没有连接用户服务、Doris或元数据库，不替代完整应用启动、Bolt、在线升级或跨主机验收。

加权路径快照的兼容性回归见[阶段三功能与存储验收](../testing/phase-3-analysis.md#功能与存储)。
