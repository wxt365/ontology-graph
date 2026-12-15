# 运行配置与元数据边界

本轮保持原默认数值，将执行和传输预算接入配置，将持久文档边界集中定义并补齐读写检查。它们不限制Doris源表规模，也不代表已经通过容量测试。

| 项目 | 默认值 | 调整入口 | 生效方式 |
|---|---|---|---|
| Frontier最终SQL总绑定值 | 32768 | `graph.query.max-final-parameters` / `GRAPH_QUERY_MAX_FINAL_PARAMETERS` | 服务重启 |
| Frontier候选及列表单元格 | 131072 | `graph.query.max-final-cells` / `GRAPH_QUERY_MAX_FINAL_CELLS` | 服务重启 |
| HTTP业务JSON请求体 | 1 MiB | `graph.http.request.max-body-bytes` / `GRAPH_HTTP_MAX_BODY_BYTES` | 服务重启 |
| 单次查询保留的层明细 | 128 | `graph.diagnostics.max-detail-layers` / `GRAPH_DIAGNOSTICS_MAX_DETAIL_LAYERS` | 服务重启 |
| 浏览器普通请求等待 | 75000毫秒 | `VITE_REQUEST_TIMEOUT_MS` | 重新打包前端 |
| 浏览器控制请求等待 | 10000毫秒 | `VITE_CONTROL_TIMEOUT_MS` | 重新打包前端 |

```yaml
graph:
    query:
        max-final-parameters: 32768
        max-final-cells: 131072
    http:
        request:
            max-body-bytes: 1MB
    diagnostics:
        max-detail-layers: 128
```

绑定值与单元格分别使用正整数，保留溢出探测空间。候选键、量词列表及原查询/量词参数共用绑定值预算，不能分别取得额外额度。单元格限制的是生成SQL的投影展开规模，包含NULL、字面量列和空关系的类型占位分支；空候选/空列表仍按该分支的投影列数计数，共享列表来源只登记一次。空聚合仍提交Doris以保留COUNT=0/null语义。计数使用long累计并在加法前检查剩余额度。查询结果字节数、路径数量和遍历总期限仍分别生效。

HTTP大小支持Spring DataSize的B/KB/MB等单位，范围1～2147483646字节，额外读取一字节检测超限；KB/MB均按1024进位。图、工作台、看板及探索接口使用同一读取器，集群业务转发使用相同配置。拒绝时返回413 BODY_TOO_LARGE，消息包含实际配置上限。执行预留等控制报文保留独立的4096字节合同；Bolt、代理响应和服务器其他协议限制不随本配置改变。

层明细配置接受0～2147483647；0不保留逐层记录，仍执行遍历、累计工作量、记录失败层序号和omittedLayers。此项与运维列表最多跟踪128个活跃查询是两个独立预算。调大层明细数量应结合账本容量及并发估算保留成本。

前端配置示例位于`frontend/.env.example`。可复制为本地Vite环境文件，或在`mvn package`/前端构建时导出对应环境变量。两个期限均接受1～3600000的整数毫秒；开发启动和构建阶段校验，非法值直接失败。浏览器等待超时不会自动取消、重试或重放服务端查询。调大服务端执行期限时还需核对JDBC socket和集群代理期限。

持久文档及迁移边界集中在`org.ontograph.metadata.storage.MetadataSizeLimits`：

| 边界 | 数值 |
|---|---:|
| 映射文档 | 4 MiB |
| 工作台草稿/看板 | 1 MiB |
| 查询修订/模型修订 | 2 MiB |
| 工作台检查/发布报告、共享库单文档及批量正文 | 8 MiB |
| 发布影响清单聚合 | 16 MiB |
| 迁移文档数量 | 10000 |
| 迁移累计正文 | 256 MiB |
| 迁移清单 | 4 MiB |
| 迁移遍历条目（含目录及辅助文件） | 30000 |

以上限制按序列化后的UTF-8字节计量。编解码器的直接调用也会在JSON解析前检查大小；工作台分域存储、FILE文档端口、共享库、分页批次和迁移工具统一引用相应边界。错误包含字节预算及已观测字节数，读取探测值可能只是首次越限的前缀。迁移清单编码后、发布迁移包之前会再次检查大小。

这些持久化边界本轮未开放为部署配置。只扩大写入端会让分页批次超过共享库8 MiB预算，并可能使旧实例和离线工具无法读取；只降低读取端会把已有历史误判为超限。扩大此类边界需要同步升级读写端、批次规模、共享库与迁移工具，并重新核验部署兼容性。本文不声称持久文档已经支持动态调整。
