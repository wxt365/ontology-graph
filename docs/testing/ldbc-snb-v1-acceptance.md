# LDBC SNB Interactive v1 只读验收方案

本方案验收Doris属性图组件的映射发布、查询API、图语义和性能，覆盖IS1、IS3、IS5、IC8及IC13五类只读查询。固定小样本的七组完整预期保存在[JSON对照文件](ldbc-snb-v1-expected.json)，由固定版本CSV独立计算并通过HTTP API校验；规模工具已完成SF0.1的27组分层验收与有界混合负载，以及SF1的28组正确性和1/8/16/16/8客户端容量。SF1指定IC13邻接超限用例已由自适应双向距离策略在原预算内完成，历史偶发超时按当前未复现关闭，详见[已知问题](../project/known-issues.md)。这些结果属于只读子集，不等于官方完整LDBC基准或大图长稳；PostgreSQL/Neo4j参考实现交叉验证仍待执行。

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

首轮集成时，在上游 PostgreSQL 或 Neo4j 参考实现加载同一快照，使用相同参数复核 JSON。记录参考端、组件和 JSON 三方结果；差异记录第一处不同的行列、参数、Schema 版本和 Doris 查询 ID。设置 `DORIS_TEST_URL`、`GRAPH_USER`、`GRAPH_PASSWORD` 以及指向上述固定提交检出的 `LDBC_V1_DIR` 后，执行 `mvn -Dtest=GraphServerTest test`。LDBC 小样本用例会创建独立 Doris 库，导入所需数据，使用 [LDBC 映射](../../examples/ldbc/schema.json) 发布图，并经 HTTP 核对七组用例的列和结果行。结束后自动清理测试库。

## 4. SF1 性能验收

1. 小样本正确性通过后，选用 Interactive v1 Datagen v1.0.0 的 SF1 初始数据及同批替换参数，记录下载地址、序列化格式和文件校验和。使用多分片数据时导入全部分片。上面的固定 ID 和预期结果仅适用于仓库小样本。[现行官方数据入口](https://ldbcouncil.org/benchmarks/snb/datasets/#snb-interactive-v1)。旧 SURF 下载清单已迁移，获取数据时以该入口为准。
2. 在同一 SF1 初始快照用参考端生成只读查询的期望结果，随后校验组件。官方 SF0.1 至 SF10 的验证参数用于对应数据版本及操作序列；使用包含更新的验证序列时要回放相应更新，每轮从相同状态开始。[Driver 三种模式](https://github.com/ldbc/ldbc_snb_interactive_v1_impls/tree/11db98cc2ba14c33492f6c0c34e68c8be7e22e5f#driver-modes)
3. 固定组件提交、Doris 版本、FE/BE 数、表布局、统计信息、缓存设置、并发数、参数序列及预热和采样次数。同组参数走两条路径：组件 API、语义等价的手写 Doris SQL。先核对结果一致，再交替采样，分别记录客户端端到端及 Doris 服务端耗时。
4. 按操作报告样本数、成功数、超时数、P50/P95、吞吐、扫描行数、交换量和查询级峰值内存。保留查询 ID、代表性 EXPLAIN 与 Profile。性能目标由发布方在运行前填写；没有目标时，结果登记为基线。报告标注「LDBC SNB Interactive v1 只读子集 / SF1」并列出覆盖操作。完整官方混合负载另需更新处理、Driver 适配及调度验收。

## 5. 每次留存

记录运行日期、组件提交、映射版本、数据提交或校验和、Doris 环境。每条用例登记参数、预期与实际行数、首个差异、结果状态及查询 ID。按首批、扩展、路径分别汇总通过数与未执行数，附 SF1 配置和逐轮数据。所有用例使用已有 Doris 服务及专用测试库，完成后清理本次创建的测试资源。

## 6. NebulaGraph Bench 的可复用范围

已阅读 [NebulaGraph Bench release-1.2 中文说明](https://github.com/nebula-contrib/NebulaGraph-Bench/blob/8e9199ee49a84e9c883fbb690765230512fa1a99/README_cn.md)。该版本声明使用 LDBC Datagen v0.3.3，通过 Nebula Importer 导入，并使用带 Nebula 插件的 k6 压测。[GO 场景](https://github.com/nebula-contrib/NebulaGraph-Bench/blob/8e9199ee49a84e9c883fbb690765230512fa1a99/nebula_bench/scenarios/go.py)测试 KNOWS 的 1、2、3 跳并返回边的 creationDate，[最短路径场景](https://github.com/nebula-contrib/NebulaGraph-Bench/blob/8e9199ee49a84e9c883fbb690765230512fa1a99/nebula_bench/scenarios/find_path.py)使用 nGQL FIND SHORTEST PATH。这些是使用 LDBC 数据编写的图查询场景，仅运行它们不能说明完整覆盖 LDBC Interactive 的标准操作。

| 内容 | 本组件的使用方式 |
| --- | --- |
| LDBC 社交网络模型、生成数据和配套参数 | 用于 Doris 源表和 Vertex/Edge/Property 映射，保留同一版本、比例因子、序列化格式和参数来源 |
| 1～3 跳、最短路径及并发阶梯 | 将场景适配为当前支持的 Cypher，先核对方向、重复行、边不复用规则、返回字段及最短路径语义 |
| Nebula Importer | 另行实现 Doris 批量导入，读取全部分片并校验导入计数，不直接执行 Nebula 导入配置 |
| Nebula k6 插件和 nGQL | 改为访问本组件 REST，或使用 Neo4j 驱动访问 Bolt；HTTP 场景可采用 k6 的 HTTP 能力 |
| 默认成功检查 | 在协议成功之外核对列、行、顺序和类型，保持本方案的独立结果对照要求 |

本项目继续以第 1 节固定的 Interactive v1 实现及其 [Datagen v1.0.0 说明](https://github.com/ldbc/ldbc_snb_interactive_v1_impls/blob/11db98cc2ba14c33492f6c0c34e68c8be7e22e5f/README.md#data-sets)为数据基线。Nebula 文档中的 v0.3.3 与本方案的数据版本不同，复用前必须核对模型、列布局及参数兼容性，不直接混用预期结果。若专门做 Nebula 横向对照，两端应加载同一份有校验和的数据，使用语义等价查询和一致的缓存、并发及结果消费条件。

## 7. 从小样本推进到规模测试

现有 `GraphServerTest.query_ldbcSmallDataset_matchesExpectedThroughApi` 仅供固定小样本验证。其导入器读取 `*_0_0.csv`、把所需文件装入内存，并断言固定的 222 人、825 条 KNOWS 等数量。不能将 SF1 目录直接传给这个入口，也不通过删除小样本断言来改造成性能工具。

建议按以下顺序补齐规模验收。

1. 先以同版本 SF0.1 跑通完整导入和已支持的只读操作，再扩展到 SF1。具体点数、边数、下载体积及磁盘占用以实际数据清单和导入报告为准。
2. 单独提供流式或批量的 Doris 导入入口，枚举全部分片，记录数据校验和、导入拒绝行和总计数。为边生成跨分片稳定的身份，保留 64 位 ID、空值和时间精度，验证端点可解析。
3. 首批性能范围沿用 IS1、IS3、IS5、IC8、IC13。以该规模的参数及同一初始快照重新生成期望结果，再增加 KNOWS 的 1～3 跳、深固定路径和有界变长场景。当前映射只覆盖所需标签和属性，扩大标准操作范围时同步补齐数据与映射。
4. 参数按所选数据集提供的替换参数或有记录的分层抽样确定。邻接场景至少区分普通起点与高出度起点，最短路径区分距离及不可达，不继续只访问合成环上的固定 32 个热点起点。
5. 沿用[单机性能验收](performance-acceptance.md)的正确性、成功吞吐、繁忙拒绝、延迟和资源回收口径。复用采样方法时，将合成环的算术预期替换为独立生成的 LDBC 预期结果，并采集代表性 Doris EXPLAIN/Profile。冷缓存测试只在可以控制缓存的专用环境执行。

本节定义规模验收目标，当前工具实现见第 8 节，具体数据规模和运行结果以每轮报告为准。规模结果按实际覆盖范围标注为 LDBC SNB Interactive v1 只读子集。

## 8. 可执行的规模验收工具

[ldbc_acceptance.py](../../tools/ldbc_acceptance.py) 已实现当前只读子集的全分片导入、独立结果校验及有界混合负载。它与原小样本 JUnit 入口独立，不修改原固定数量断言。需要 Java 21、Python 3.10+、已构建的最终 JAR 和固定提交的查询模板。下载 `.tar.zst` 数据还需要 zstd。

选择官方 `CsvMergeForeign-StringDateFormatter` 格式，将解压后含 `dynamic/` 和 `static/` 的目录传给 `--data`。工具处理当前映射所需的 person、place、post、comment、person_knows_person 全部分片，未导入的其他 LDBC 类型不计为覆盖。SF 比例因子由调用者指定，必须与实际数据包一致。

```bash
set -euo pipefail
mkdir -p target/ldbc-cache/sf0.1
curl -fL \
  https://datasets.ldbcouncil.org/snb-interactive-v1/social_network-sf0.1-CsvMergeForeign-StringDateFormatter.tar.zst \
  -o target/ldbc-cache/sf0.1.tar.zst
zstd -t target/ldbc-cache/sf0.1.tar.zst
zstd -dc target/ldbc-cache/sf0.1.tar.zst | tar -xf - -C target/ldbc-cache/sf0.1
```

先按第 1 节检出参考仓库，配置 `JAVA_HOME`、现有 Doris 的根连接 `DORIS_TEST_URL`、`GRAPH_USER`、`GRAPH_PASSWORD`。`DORIS_STREAM_LOAD_URL` 是显式指定、可从运行工具的机器访问的 BE HTTP(S) 根地址，例如 `http://doris-be:8040`。工具不携带凭据跟随 HTTP 重定向，Docker 环境应使用已映射的 BE 端口。

```sh
GRAPH_LDBC_TESTS=true python3 tools/ldbc_acceptance.py \
  --data target/ldbc-cache/sf0.1/social_network-sf0.1-CsvMergeForeign-StringDateFormatter \
  --reference /path/to/ldbc_snb_interactive_v1_impls \
  --archive target/ldbc-cache/sf0.1.tar.zst \
  --scale-factor 0.1 --rounds 3 \
  --load-seconds 15 --concurrency 1 4 8 16 \
  --output target/ldbc-sf01-run
```

输出目录必须尚不存在。SF1 采用官方同名 `sf1` 数据包，修改源目录、`--archive`、`--scale-factor 1` 和输出目录即可。所有运行均在随机 `graph_perf_` 测试库及独立服务中执行，结束后删除本轮测试库和 FILE 元数据，不改变既有 Doris 配置或业务库。

可通过 `--operations IS1 IS3 IS5 IC8` 显式选择操作范围，默认仍覆盖五类。某类操作未通过时，可单独运行其余已通过操作的负载，但必须记录所选范围，不能将子集通过改记为完整五类通过。

排查并发退化时，使用`--operations IS1 IS3 IS5 IC8 --warmup-seconds 20 --load-seconds 20 --concurrency 8 16 16 8`，再以相反顺序复验。`--admission-max-queued 8 --admission-wait-ms 50`对应当前默认有界等待，`--admission-wait-ms 0`用于立即拒绝对照；执行额度和连接池仍各为8。报告记录这些设置，并将混合预热与正式采样分开。比较成功吞吐、尾延迟、繁忙数及CPU，不把快速拒绝计为成功吞吐。

源数据和报告放在`target/`时，运行前应另做本地备份；`mvn clean`及统一检查工具的`package`组会删除该目录。已有验收数据期间只执行不带`clean`的构建，或把数据和证据放到独立目录。

### 导入和正确性

CSV 按行转换为 JSON Lines，SQLite 每批 2,000 行建立独立对照库。源头检查表头、列数、64 位 ID、毫秒时间精度、身份唯一性、Message 身份重叠和端点完整性。KNOWS 边用相对分片路径与数据行号组合生成稳定身份。源文件、转换文件及可选原始压缩包均记录本地 SHA-256，未将本地计算值宣称为官方发布的校验和。

Stream Load 每批约 16 MiB，启用 strict_mode 和零过滤比例，核对每批总数、导入数、过滤数及未选择数。遇到 Publish Timeout 只等待可见性，不重试写入；后续通过 JDBC 核对实际表及 Message 视图计数。实际表布局为 4 桶、单副本，不能直接当作生产推荐布局。

参数来自同一初始快照的确定性分层抽样。人员按无向好友度选择最低、10%、50%、90% 和最高位置，分别验证 IS1、IS3、IC8。IS5 在帖子和评论中分别选择头、中、尾。IC13 由独立 Python BFS 按实际存在的距离及不可达类别选取端点，其中零跳属于本组件的边界合同用例，不作为官方 Driver 参数覆盖的证明。每个数据包的参数和完整预期结果单独写入 cases.json，不借用小样本固定 ID 或包含更新序列的官方预期。

IS1/IS3/IS5/IC8 的结果由本地 SQLite 从源 CSV 计算，再核对 Doris JDBC 等价 SQL 和组件 REST。IC13 由独立 BFS 核对 REST。比较保留列序、行序、重复行及数值类型，只对时间列做 UTC 毫秒归一化。上游 Cypher 文件的 SHA-256 固定到第 1 节提交，防止无意使用不同版本的模板。此对照不替代 PostgreSQL/Neo4j 参考实现交叉验证。

### 采样与报告

先对每组参数执行一次带执行摘要的正确性检查，再按固定种子的随机顺序执行 `--rounds` 轮串行采样。少量串行样本仅用于回归与初步延迟观察，不形成稳定 P95 或最大吞吐结论。

`--load-seconds` 大于 0 时，按 `--concurrency` 顺序运行闭环 REST 混合负载，轮换上述参数。混合负载中每个工作线程独占并复用 HTTP 连接，单次正确性与控制请求使用短连接；REST延迟从请求发起计至响应正文读取完成，包含实际连接建立和传输，响应JSON解析及独立校验仍属于闭环工作量，但不计入该延迟值。不把客户端延迟与仅执行SQL的耗时直接相减。成功、QUERY_BUSY 和未知错误分别计数，成功响应均验证完整结果；任一未知错误或某类操作没有成功覆盖均使本轮失败。逐条验收遇到查询失败时保留原执行摘要并继续其余可执行用例，存在未通过用例时不进入压测。按操作报告成功数及延迟，另记录总成功吞吐，繁忙请求不计成功。

report.json 记录 JAR 指纹、数据及查询基线、导入批次、实际计数、参数覆盖、单次执行摘要、串行原始延迟、混合负载结果和资源样本。计时前后均有独立工作，因此不能用进程总时长计算 QPS。结束时保留负载后的立即采样，并跨过 HikariCP 池指标的一秒缓存周期再次独立采样，活动查询、借出连接和等待连接仍必须全部归零；同时核对服务异常日志及连接池关闭。关闭只清理本轮服务与数据库，保留本地源数据和报告便于复核。

负载参数频率为本工具的分层子集轮换，未实现官方 Driver 的调度、更新流和操作频率。Doris Profile 尚未关联时扫描量继续为未知。测试默认不启用，只有显式设置 GRAPH_LDBC_TESTS=true 才能执行。

### SF1一小时持续负载

历史失败（2026-12-16）：第二轮在2122.32秒发生7次非繁忙失败及收尾失败；第三轮保持相同产物、工具和预算，28组REST/Bolt正确性与60秒预热通过，正式窗口运行2572.85秒、完成1,187,493次正确查询后出现一次Bolt `ServiceUnavailable`。本轮没有新的JDBC断链日志，但发现未认证关闭连接持续占用额度，独立对照已确认该缺陷，后续修复依据见[VAL-007](../project/known-issues.md#val-007未认证bolt连接在线程拒绝后未回收)。第三轮原始cleanup为PASS，关闭日志仍报告24个Bolt连接未在15秒内终止；两类证据分别保留。事后三入口核对三轮测试库及对应会话均为0。历史FAIL不改写，更早Modern一小时或SF1短窗口通过不能代替本项。

第四轮已通过（2026-12-16）：集成Bolt连接回收及多FE在途取消修复，原16客户端、8执行额度、8连接、5秒遍历预算保持不变。28组REST/Bolt正确性及60秒预热通过，正式窗口运行3600.17秒，完成2,114,177次正确查询，成功吞吐587.24次/秒，繁忙4,661次（0.22%），未知错误为0。其中40次为Bolt工作线程繁忙，其余为查询准入繁忙；不重试失败请求。

| 操作 | 正确请求数 | P95（毫秒） | P99（毫秒） |
| --- | --- | --- | --- |
| IS1 | 377,401 | 41 | 77 |
| IS3 | 377,603 | 222 | 477 |
| IS5 | 453,531 | 35 | 66 |
| IC8 | 377,612 | 50 | 97 |
| IC13 | 528,030 | 116 | 176 |

分位数为1毫秒桶上界，各协议数据在原始报告分别保留。IS3的REST P95/P99为37/68毫秒、Bolt为411/591毫秒，此差异已观测，尚未通过独立对照确定原因，不能直接归因于服务端协议开销。本轮为闭环子集负载，不是最大QPS或官方全量LDBC分数。

负载后查询、Hikari借出/等待、Bolt活动/未认证连接、预留/缓冲结果及缓冲行全部归零。基线到回收：线程81→81，文件描述符166→150，连接创建累计7→23；JMX可见直接缓冲约21.36 MB。Bolt/Hikari优雅关闭无超期，三入口只读核对本轮测试库和会话残留均为0，前三轮报告指纹核对未改变。新包SHA-256为`3a26f94d76d2a40518007af39c95cd28353fd6dc6c82b74b3dba5f9d731d23fa`。该轮普通组的独立断连管线异常VAL-009随后以确定性反例和关闭顺序修复解决，最新619项普通及64项真实Doris回归通过；不能将第四轮SF1结果自动套用于新包，也不证明历史源端通信中断根因已修复。

第五轮使用VAL-009修复后的新包，28组双协议正确性和60秒预热通过，正式窗口最后采样924.03秒、461,807次正确查询、未知错误0。用户要求停止后，原始报告保留KeyboardInterrupt/FAIL并独立注明USER_ABORTED；资源归零、Bolt/Hikari优雅关闭、三入口本轮库及会话清理通过。未完成配置时长，不能作为新包一小时或完整性能结论。

Modern小图的持续负载用于验证协议及资源生命周期；SF1的短窗口容量采样用于验证规模查询。两项通过不能合并解释为SF1一小时稳定性通过。大图长稳必须在同一份SF1初始快照上持续执行并独立判定。

先安装可选的[Bolt客户端依赖](../../tools/requirements-ldbc.txt)，再运行：

```sh
python3 -m pip install -r tools/requirements-ldbc.txt

GRAPH_LDBC_TESTS=true python3 tools/ldbc_acceptance.py \
  --data /path/to/social_network-sf1-CsvMergeForeign-StringDateFormatter \
  --reference /path/to/ldbc_snb_interactive_v1_impls \
  --archive /path/to/social_network-sf1-CsvMergeForeign-StringDateFormatter.tar.zst \
  --scale-factor 1 --rounds 1 --analyze \
  --warmup-seconds 60 --load-seconds 3600 --concurrency 16 \
  --protocols rest bolt --sustained \
  --output target/ldbc-sf1-mixed-hour
```

环境变量与上文相同，复用已有Doris，仅创建和清理本轮随机库。`--analyze`只对本轮五张表同步收集统计信息；不修改Doris全局配置或共享缓存。16个客户端按索引分为8个REST与8个Bolt客户端，均轮换全部五类操作和分层参数；Bolt使用自动提交并完整消费结果，不使用托管事务重试API。

Bolt延迟从RUN发起计至完整消费结果及转换标量值完成，独立结果校验不计入该延迟。REST与Bolt的原生客户端接收路径不同，报告按协议分别保留分位数，不将两者差值直接归因为服务端协议开销；总成功吞吐按完整闭环工作量统计。

服务仍使用默认8个执行额度、8个Doris连接、8个准入等待位置和50毫秒等待，原查询预算保持不变。Hikari保留默认30分钟连接寿命，一小时验收须实际观察到连接创建计数增加；Bolt驱动连接寿命为45秒，须将该差异保留在报告中。查询前按协议校验列序、结果值和类型，Bolt不提供REST的映射版本/截断字段，不伪造这些字段。

`--sustained`启用固定1毫秒延迟直方图，P50/P95/P99为桶上界，超过60秒的溢出桶单独计数，相应分位数若落入溢出桶则为null。它不会累计保存每次请求的浮点样本，也不会在10万次请求时停止。负载超过600秒时自动采用此模式，允许的最长配置为86400秒；参数上限不代表已验证一天稳定性。普通短采样仍有10万次保护上限，触及上限按未完整执行判定FAIL，不能只凭结果正确判为通过。

正式窗口必须完成配置时长，每个协议的每类操作均有正确结果，未知错误和超时为零；繁忙单列，沿用Modern专项最多10%的保护条件，不将其解释为业务SLO。Bolt的`Neo.TransientError.Request.NoThreadsAvailable`由官方工作线程池拒绝调度时返回，在`busyReasons`中单独记为`bolt-worker`，与查询额度的`query-admission`分开；不计为成功，不重试当前RUN或PULL，也不把其他TransientError一概视为繁忙。每秒保留累计成功/繁忙计数及JVM、连接池和进程资源采样。

停止负载后先关闭Bolt客户端，再在服务仍运行时立即采样，并跨过Hikari的一秒指标缓存周期独立复采。活动查询、借出及等待连接、Bolt活动/未认证连接、预留/缓冲结果及缓冲行均须归零，缺失指标不能当作零；失败提前停止也检查资源。线程和文件描述符不高于预热后基线加16，并核对Bolt/Hikari优雅关闭及随机库清理。即使出现关闭完成标记，Bolt连接终止超期或连接监听器回调失败仍判清理FAIL；历史报告若遗漏这些检查，保留原字段并另行记录审计结论。

`report.json`记录准备、导入、校验、预热、负载和回收阶段；持续窗口的`load-progress.json`原子更新在途进度，最终结论仍以包含清理结果的`report.json`为准。原始失败和中断报告保留，不通过扩大执行预算、自动重试查询或覆盖失败轮次来取得通过。该场景仍是LDBC只读子集，不覆盖官方完整调度、更新流或生产SLO。
