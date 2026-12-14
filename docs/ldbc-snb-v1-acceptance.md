# LDBC SNB Interactive v1 只读验收方案

本方案用于验收 Doris 属性图组件的映射发布、查询 API、图语义和性能。首先在小样本上验 IS5、IS1，再随功能交付启用 IS3、IC8、IC13。七组输入、结果列和完整预期行已保存为 [JSON 对照文件](ldbc-snb-v1-expected.json)。这些值由固定版本的 CSV 独立计算。IS1、IS5、IS3、IC8 和 IC13 共七组用例已通过 Doris HTTP API 验收。参考实现交叉验证及 SF1 压测待执行。

## 1. 获取同一份输入

```sh
git clone https://github.com/ldbc/ldbc_snb_interactive_v1_impls.git
git -C ldbc_snb_interactive_v1_impls checkout --detach 11db98cc2ba14c33492f6c0c34e68c8be7e22e5f
```

使用该提交的 `postgres/test-data/{dynamic,static}`。查询正文取自 `cypher/queries/interactive-{short,complex}-N.cypher`，去掉文件开头的注释及客户端示例参数，保留查询语义，参数值取 JSON 中的 `parameters`。SQL 参考实现位于 `postgres/queries`。整个正确性测试使用同一初始快照。[上游固定提交](https://github.com/ldbc/ldbc_snb_interactive_v1_impls/tree/11db98cc2ba14c33492f6c0c34e68c8be7e22e5f)

## 2. 导入 Doris 并发布映射

连接已有 Doris，在本轮专用库中导入下表列出的文件。CSV 为 UTF-8，竖线分隔，首行是表头。ID 按 64 位整数导入，生日保留日期，事件时间保留 UTC 毫秒。可空的回复外键按空值处理。`person_knows_person` 的前两列都叫 `Person.id`，导入时按列位置分别命名为起点和终点。

| 图元素 | 来源及映射检查 |
|---|---|
| Person、City | dynamic/person 映射为 Person，static/place 中 type 为 city 的行映射为 City。person.place 指向 place.id，形成 IS_LOCATED_IN。 |
| Message、Comment | dynamic/post 和 dynamic/comment 通过 Doris 视图 UNION ALL，发布统一的 Message 标签。通过 `identityLabels` 声明 `Comment → Message`。`Comment` 视图的 ID 必须是 `Message` 的子集且类型一致。显式匹配 Comment 时使用其属性，未指定标签时只通过 Message 计入一次。 |
| HAS_CREATOR | 从帖子或评论 ID 指向 creator 指定的 Person。IS5 用同一标签、映射版本和查询覆盖两种消息。 |
| KNOWS | dynamic/person_knows_person 的每行代表一段好友关系，creationDate 是边属性。无向查询要同时考虑两端，关系在一次匹配中仅计一次。 |
| REPLY_OF | 每条评论通过非空的 replyOfPost 或 replyOfComment 指向原 Message。以直接回复关系验 IC8。 |

发布前按源数据核对 Person **222**、Post **5,924**、Comment **2,218**、Message **8,142**、KNOWS **825**。核查点 ID 在各标签内唯一、边 ID 稳定、每条边两端可解析，记录发布得到的映射版本。对 Comment 同时具有 Message 身份的情况，需验证两种标签下均能关联到正确的作者。

## 3. 正确性用例及通过条件

| 批次 | 用例与输入 | 检查重点 |
|---|---|---|
| 首批 | IS5，帖子 343597383680、评论 206158430246 | 分别只返回一行。作者为 8796093022220 / Jose Alonso、4398046511146 / Ali Achiou。验外部命名参数和三个结果列别名。 |
| 首批 | IS1，人员 8796093022220 | 返回 Jose Alonso、城市 ID 1073，八列均与 JSON 一致；校验生日和注册时间精度。 |
| 扩展 | IS3，人员 2199023255634 | 恰有两位好友，一条原始边以此人为起点，另一条以此人为终点。按建立时间降序、好友数字 ID 升序比对。 |
| 扩展 | IC8，人员 143 | 原始样本中有 135 条直接回复候选。按回复时间降序、评论数字 ID 升序返回前 20 行，含正文与作者。 |
| 路径 | IC13，从 8796093022357 分别到 8796093022390、2199023255591 | 两端人员均存在。无向最短距离分别为 2、-1（不可达），每组返回一行。 |

按 JSON 的 `operation` 选择模板，向开发完成后的查询 API 提交原查询和 `parameters`。先比较列名和列序，再按 `rows` 逐行比较类型、值、行数和顺序；保留重复行。时间戳统一为 UTC 毫秒，允许同一时刻的不同文本表示。对于尚未支持的操作，登记为待实现或未通过，保留该操作的参数与差异。

首轮集成时，在上游 PostgreSQL 或 Neo4j 参考实现加载同一快照，使用相同参数复核 JSON。记录参考端、组件和 JSON 三方结果；差异记录第一处不同的行列、参数、Schema 版本和 Doris 查询 ID。设置 `DORIS_TEST_URL`、`GRAPH_USER`、`GRAPH_PASSWORD` 以及指向上述固定提交检出的 `LDBC_V1_DIR` 后，执行 `mvn -Dtest=GraphServerTest test`。LDBC 小样本用例会创建独立 Doris 库，导入所需数据，使用 [LDBC 映射](../examples/ldbc/schema.json) 发布图，并经 HTTP 核对七组用例的列和结果行。结束后自动清理测试库。

## 4. SF1 性能验收

1. 小样本正确性通过后，选用 Interactive v1 Datagen v1.0.0 的 SF1 初始数据及同批替换参数，记录下载地址、序列化格式和文件校验和。使用多分片数据时导入全部分片。上面的固定 ID 和预期结果仅适用于仓库小样本。[数据下载与生成说明](https://github.com/ldbc/ldbc_snb_interactive_v1_impls/tree/11db98cc2ba14c33492f6c0c34e68c8be7e22e5f#data-sets)
2. 在同一 SF1 初始快照用参考端生成只读查询的期望结果，随后校验组件。官方 SF0.1 至 SF10 的验证参数用于对应数据版本及操作序列；使用包含更新的验证序列时要回放相应更新，每轮从相同状态开始。[Driver 三种模式](https://github.com/ldbc/ldbc_snb_interactive_v1_impls/tree/11db98cc2ba14c33492f6c0c34e68c8be7e22e5f#driver-modes)
3. 固定组件提交、Doris 版本、FE/BE 数、表布局、统计信息、缓存设置、并发数、参数序列及预热和采样次数。同组参数走两条路径：组件 API、语义等价的手写 Doris SQL。先核对结果一致，再交替采样，分别记录客户端端到端及 Doris 服务端耗时。
4. 按操作报告样本数、成功数、超时数、P50/P95、吞吐、扫描行数、交换量和查询级峰值内存。保留查询 ID、代表性 EXPLAIN 与 Profile。性能目标由发布方在运行前填写；没有目标时，结果登记为基线。报告标注「LDBC SNB Interactive v1 只读子集 / SF1」并列出覆盖操作。完整官方混合负载另需更新处理、Driver 适配及调度验收。

## 5. 每次留存

记录运行日期、组件提交、映射版本、数据提交或校验和、Doris 环境。每条用例登记参数、预期与实际行数、首个差异、结果状态及查询 ID。按首批、扩展、路径分别汇总通过数与未执行数，附 SF1 配置和逐轮数据。所有用例使用已有 Doris 服务及专用测试库，完成后清理本次创建的测试资源。
