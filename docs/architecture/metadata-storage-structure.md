# 元数据存储职责

映射与工作台仍使用既有文档格式、摘要、发布意向和版本标识。此次只隔离职责，不执行数据迁移，不引入业务查询结果缓存。

| 组件 | 职责 |
|---|---|
| MappingStore / WorkbenchStore | 图级互斥、CAS、跨文档引用及发布前关联重核 |
| MappingHistory | 在调用方持有的锁或事务中核对不可变版本、写历史、最后推进当前映射。预写历史不单独作为提交证据 |
| MappingDocumentCodec | 发布映射的严格JSON及版本/发布关联校验，4 MiB预算 |
| WorkbenchCodec | 草稿、模型、查询、看板、意向和报告的编解码、规范化摘要、记录内关联及原有字节预算 |
| DorisSchemaValidator | Doris表列、原生BOOLEAN、键/端点类型校验；保留取消、期限及观测 |
| DocumentStorage / DocumentKey | 相对文档键、字节读取/写入、分页/批读、命名空间和事务端口；不依赖物理目录 |
| MetadataDocuments | 公共读写预算及兼容旧Path调用；业务Store使用DocumentKey |
| FileDocumentStorage | 物理路径、原子替换、文件及目录fsync、文件目录的排序选择策略 |
| JdbcDocumentStorage / MetadataDatabase | PG/MySQL 存储适配、图索引、数据库事务及锁，不创建本地数据目录 |
| MetadataDocumentQueries | 文档点读、一次 IN 批读与目录分页，复用当前事务的连接和剩余期限 |

DocumentKey沿用原键规则，拒绝宿主路径、空段、`.`和`..`；根命名空间不能作为文档读取。GraphName集中沿用原图名校验。单次批读最多128键且总预算8 MiB；列表继续采用排他游标和原文件/二进制排序。数据库后端不得为模拟目录进行全资产扫描。

FILE的事务端口只执行回调，仍依靠原维护闸门、文件锁、提交点和原子替换保证既有合同，**不具备数据库多文档回滚能力**。JDBC保留原图锁、嵌套回滚、失联提交不自动重放、维护冻结和跨实例可见性。迁移校验仍分两遍核验完整快照及关联，正文通过共同有界解码入口读取，不自行绕过codec。

回归证据包括FILE合同、损坏/摘要/引用/CAS、真实PG/MySQL分页读取计数、跨实例协作、冻结与正反向迁移。最终旧验收状态对照还需比较完整模型、草稿、看板与四份列表。统一入口见[检查说明](../testing/checks.md)，原生产ENV/VAL问题保持独立。
