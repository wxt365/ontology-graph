# 图服务门面与领域协作者

2026-12-14。GraphService保持HTTP、Bolt和工作台使用的公开方法及响应记录；发布、质量、探索和绑定分析分别由包内协作者负责。所有协作者在唯一正式构造入口组装，不注册额外Spring服务，不复制连接池、映射存储或并发额度。

| 组件 | 职责 | 资源和一致性边界 |
|---|---|---|
| GraphService | 协议无关门面、启动身份检查、映射读取和轻量目录委派 | 一个正式构造入口创建共享协作者，保留PublishedSchema、Result及PreparedPublication合同 |
| GraphPublicationService | 映射发布、不可变模型发布、历史/回滚及幂等恢复 | 先确认已提交证据；Doris校验在原作用域，短提交仍由原MappingStore完成 |
| GraphQualityService | 草稿结构/列检查、未发布预览、草稿和已发布质量诊断 | 结构检查先于Doris访问；预览使用原DorisQueryExecution及冻结模型的独立身份 |
| GraphExplorationService | 元素定位、邻居分页、双端点路径准备和版本核对 | 每个服务实例一份NeighborExpansion状态，查询前重读映射；执行仍在原查询作用域 |
| QueryBindingInspectionService | 查询资产绑定校验及发布前后的源端影响分析 | 只编译和读取元数据；一份报告共享原物理列缓存，不跨请求缓存、不保存工作台文档 |
| DorisQueryExecution | Cypher/探索的编译、连接、执行、归一化、观测和释放 | 维持统一取消与执行阶段顺序，不拆散结果、连接和额度的回收 |
| DorisMetadataExecution | 发布、目录、检查和影响分析的短元数据作用域 | 所有领域复用同一个Semaphore及原DataSource；保持原操作/阶段指标和异常抑制顺序 |

查询绑定校验的“编译后借连接”是保留的特殊作用域：先做文本/取消检查，再认领共享额度，在额度内编译和验证参数，随后才借Doris连接。不能为了调用通用元数据回调而提前借连接或嵌套认领额度。QueryAdmissionTest在真实编译入口控制时序，验证过载时查询、资产、质量、目录及影响分析不会绕过同一额度。

GraphService原有公开方法和记录的签名通过提取前源码独立编译对照。便捷测试构造已移到src/test中的GraphServiceFixture，工厂只补默认限制和可空测试存储，并调用正式构造器；不会随部署包发布。实际Spring装配由GraphServiceAssemblyTest覆盖，包括唯一构造选择和原@PostConstruct Doris身份检查。

跨域工作台事务仍由WorkbenchService/WorkbenchStore及其原分域存储协调，本轮没有把Doris检查包进新的共享元数据库事务。DDL、JSON、摘要、提交点、Doris SQL、查询期限和取消策略没有因此改变。
