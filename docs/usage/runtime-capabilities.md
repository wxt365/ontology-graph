# 运行实例读取能力与升级预检

2026-12-14。新增直连能力接口及`runtime-review`维护命令，核对目标快照所需读取能力与每个指定实例的实际响应。该功能是只读检查证据，不登记租约、不持有冻结锁，也不自动阻止不兼容实例接流；预检通过后仍须执行原冻结、确认导入或维护流程。

## 运行实例接口

`GET /runtime/capabilities`沿用业务HTTP认证；未配置账号时仍受原回环监听限制。接口不访问Doris、元数据库或成员表，返回`Cache-Control: no-store`，包含：

| 字段 | 含义 |
|---|---|
| format | 接口合同版本，当前为1 |
| instanceId | 与HTTP执行、游标和集群登记相同的启动代次；重启会变化 |
| clustered、node | 是否启用集群及本节点配置名称；单节点模式node为null |
| configuredNodes | 本程序配置的集群节点名称集合，单节点模式为空；不公开地址或连接配置 |
| state | 本地准入状态，可能为STARTING、READY、DRAINING、UNAVAILABLE或STOPPING |
| readerCapabilities | 当前代码支持的读取能力：query-history-expiration-v1、reachability-assets-v1、local-graph-analysis-assets-v1 |

接口在排空时仍直达本进程，不按执行标识转发，也不为探测恢复接流。返回200仅表示能力描述可读取；state不是独立Doris健康检查，也不证明此进程指向正确的数据状态。

## 快照与目标清单

先按[离线维护](query-history-maintenance.md)生成含到期凭据的新包，或取得准备导入的包。命令使用[导入审查](snapshot-import-admission.md)的完整校验与能力推导，自动绑定实际快照摘要，不能仅由调用方填一个能力字符串。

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
python3 tools/metadata_migration.py --jar "$JAR" runtime-review "$BUNDLE" "$TARGETS"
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

## 准入仍需部署流程保证

报告是时间点观测，digest用于核对内容，不是签名或授权凭据；导入/应用接口当前不接收该报告作为自动授权。预检与后续维护之间没有跨节点锁，节点可能重启、增减或恢复旧程序。configuredNodes仅是各受检程序的配置，不能发现未登记的旧程序、旁路入口、其他FILE应用或遗漏的独立部署，也不校验各实例是否连接同一元数据库。

停止不兼容旧应用和工具、完整列出所有入口、保持源冻结、核对兼容程序和正确状态、切流及解冻仍由部署方执行。[共享库事务应用](database-query-expiration.md)、[FILE前向恢复](file-query-expiration.md)和[确认导入](snapshot-import-admission.md)保留原能力声明与摘要确认，不因一次预检通过而放宽。共享库可另行显式启用[持久读取门槛](metadata-reader-floor.md)，校验启动与健康；新版集群已增加[周期门槛自查](cluster-reader-admission.md)，非集群共享库已有[周期读取准入](standalone-reader-admission.md)；旧程序的强制隔离、自动清理及生产发布验收仍未完成。

## 验证入口

```sh
mvn -o -Dtest=RuntimeCapabilitiesTest,RuntimeCapabilityRoutingTest,RuntimeCapabilityReviewTest,HttpSecurityTest,WorkAdmissionTest,ClusterLifecycleTest,MetadataMigrationTest,MetadataRetentionTest,QueryExpirationBuildTest,SnapshotImportAdmissionTest,DatabaseExpirationTest test
```

MVC测试使用实际业务认证链；网络用例只访问测试自建的随机回环HTTP服务，覆盖代次与节点名单、认证头传输、能力缺失、旧服务/重定向、正文预算、慢流及总预算。没有连接用户服务、Doris或元数据库，不替代完整应用启动、Bolt、在线升级或跨主机验收。

首次普通组66项有11项错误：10项被沙箱禁止监听回环端口，1项使用了默认替身不支持的final类。授权隔离端口并移除该无关测试依赖后，增加名单完整性用例至67项通过；复核补齐未知状态拒绝和未知能力过滤后再次通过。部署包测试首次因隔离切片继承完整readiness分组、缺少未装配的Doris探针而拒绝启动，仅将切片分组限定为实际存在的readinessState后通过。未修改产品健康检查、期限或自动重试规则。原失败证据保留，未启动完整GraphServer、运行真实Doris/元数据库/Bolt或更新用户验收进程，既有ENV/VAL及暂停事项保持。
