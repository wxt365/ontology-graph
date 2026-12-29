# 用一张图查询同一 Doris 实例的多个库

**每个顶点、每条边都必须分别填写 `catalog`、`database` 和 `table`，单库和跨库使用同一种格式。** 例如 A 库和 B 库各有一张同名实体表，C 库保存关系。完整的[映射示例](../../examples/multi-database/schema.json)把它们连接成 `Origin → LINKS → Target`。启用该功能无需增加连接池或复制业务行。

## 映射时怎样填写完整表名

先确定一张表在 Doris 里的完整名称，例如 `internal.db_b.entity`。在工作台按顺序选择下列三项。使用 JSON 发布时，三个字段放在每个顶点或边自己的映射对象里，不能把整个名称填入 `table`。

| 字段 | 在哪里找 | 示例值 |
| --- | --- | --- |
| `catalog` | Doris 中的 Catalog。内置库填写 `internal`，外部库填写 Doris 已挂载的 Catalog 名 | `internal` |
| `database` | 该 Catalog 中的物理库名，不能填平台连接代号 | `db_b` |
| `table` | 该库中的表名或视图名，只写最后一段 | `entity` |

一张图里的三个元素可以分别选库。两个点即使都叫 `entity`，甚至 ID 都为 1，也按各自的映射读取。

| 图元素 | catalog | database | table | 列如何使用 |
| --- | --- | --- | --- | --- |
| 顶点 `Origin` | internal | db_a | entity | `id` 为身份键，`name` 映射为同名属性 |
| 顶点 `Target` | internal | db_b | entity | 同样使用 `id` 和 `name`，数据取自 B 库 |
| 边 `LINKS` | internal | db_c | links | `edge_id` 标识边，`origin_id` 连到 Origin 的 id，`target_id` 连到 Target 的 id |

例如，[完整 Schema](../../examples/multi-database/schema.json) 中的目标顶点写成下面这样。

```json
{
  "Target": {
    "catalog": "internal",
    "database": "db_b",
    "table": "entity",
    "id": "id",
    "properties": {"name": "name"}
  }
}
```

`Target` 是图标签，`entity` 是物理表。属性写成 `"客户名称": "name"` 会违反技术标识符约束，需要中文展示时在工作台填写显示名称。物理列名也只填单段，不要在 `id`、`src`、`dst` 或属性列前添加库名。边的 `from` 和 `to` 填图标签，两端列来自边表。复合身份键按数组顺序逐列对应，类型和长度也要匹配。

### 必填项和常见错误

| 用法 | 实际行为 |
| --- | --- |
| 单库、跨库或跨 Catalog | 每个元素都写全三段。单库只允许 `internal` 和启动时 JDBC 连接选中的数据库。跨库需另启用多库模式 |
| 只写 `"table":"entity"` | 发布返回 400，错误消息指出具体顶点或边。不会从 JDBC 连接推断库名 |
| 暂未选表的工作台草稿 | 可以保存未完成的元素。选表后必须同时保存 Catalog 和数据库。未完成的映射不能发布 |
| 想切回默认库 | 将该元素改为 `internal`、实际库名和表名，重新校验并条件发布 |
| 缺少任一段，或传入空串、null | 发布拒绝。字段名区分大小写，值必须为独立的标识符 |
| 写 `"table":"db_b.entity"` 或 `"table":"internal.db_b.entity"` | 拒绝。将名称拆成三个字段，也不需要手写反引号 |

查询时只使用已发布的图名和 Cypher 标签，例如在图 `three-databases` 中执行 `MATCH (n:Target) RETURN n.name` 得到 B。HTTP 路径是 `/graphs/three-databases/query`，Neo4j 驱动使用 `session(database="three-databases")`。这两个位置都填图名。切换物理库需要修改对应映射并发布新版本。

## 1. 准备库与只读账号

仅在独立测试环境运行[示例 SQL](../../examples/multi-database/setup.sql)，需要三个未占用的库名。用有建库权限的管理账号执行，遇错停止。应用使用单独的只读账号。以下以已创建的 `og_reader` 为例，生产部署按需要收窄到表或视图。

```sql
GRANT SELECT_PRIV ON db_a.* TO 'og_reader';
GRANT SELECT_PRIV ON db_b.* TO 'og_reader';
GRANT SELECT_PRIV ON db_c.* TO 'og_reader';
```

使 `GRAPH_JDBC_URL` 指向同一 Doris 的 `db_a`，例如 `jdbc:mysql://doris-fe:9030/db_a`。通过部署环境设置 `GRAPH_USER`、`GRAPH_PASSWORD`，远程访问另配 [HTTP](http-authentication.md) 和 [Bolt](service-reference.md) 认证。不要把服务凭据发给终端用户。所有图共用 Doris 服务身份，平台仍负责用户和应用的业务授权。

## 2. 升级与启用

新装单库服务无需开启多库开关。工作台会自动选中唯一可用的 Catalog 和数据库。多库部署先更新所有服务实例、维护工具与工作台，切换期间停止写入，避免混跑。逐实例请求 `GET /runtime/capabilities?format=2`，要求返回 `format=2`，`readerCapabilities` 含 `qualified-source-v1`，`mappingCapabilities` 含 `qualifiedTable` 和 `crossDatabase`。外部来源还需要 `crossCatalog`。旧实例可能忽略参数并返回 v1，此时停止同步。能力描述和实际授权分别检查。

**已有裸表映射的部署**请先用原版本冻结并备份。保留原状态目录和旧包，使用新的状态目录或空元数据库，在外部副本中按实际来源补全每个元素，再重新发布并核对查询、看板及应用绑定。缺少位置的历史不能直接导入或回滚，读取旧图会返回 409 `INCOMPLETE_SOURCE_LOCATION`，也可能阻止图列表加载。不要直接编辑历史、摘要或指针。

停写、排空并备份元数据、独立 WCC 作业目录和原配置。以下命令从仓库根目录使用 Java 21 执行，针对独立 FILE 状态目录。以下 STATE 仅指新目录或已经符合三段要求的状态目录。请保存 TOKEN 和备份，所有命令成功再解冻。

```sh
export JAR=target/doris-graph-0.1.0-SNAPSHOT.jar
export STATE=.ontograph/schemas
export GRAPH_STATE_DIR="$STATE"
TOKEN=$(python3 -c 'import uuid;print(uuid.uuid4())')
mkdir -p "$STATE"
python3 tools/metadata_migration.py --jar "$JAR" file-freeze "$STATE" "$TOKEN"
python3 tools/metadata_migration.py --jar "$JAR" file-export "$STATE" "before-$TOKEN" "$TOKEN"
python3 tools/metadata_migration.py --jar "$JAR" file-reader-floor-enable "$STATE" "$TOKEN" qualified-source-v1
python3 tools/metadata_migration.py --jar "$JAR" file-reader-floor-status "$STATE"
python3 tools/metadata_migration.py --jar "$JAR" file-thaw "$STATE" "$TOKEN"
```

共享库按[共享库读取门槛](metadata-reader-floor.md)部署 V004、冻结和备份，使用 `db-reader-floor-enable "$TOKEN" qualified-source-v1`，核对后解冻。不要在 Doris 业务库上安装元数据表。

将以下内容保存为部署配置 `sources.yml`，使用 `java -jar "$JAR" --spring.config.additional-location=file:./sources.yml` 启动。Docker 版可将配置只读挂载，通过 `SPRING_CONFIG_ADDITIONAL_LOCATION` 指向容器内文件，持久卷中的元数据要先完成同样的门槛设置。

```yaml
graph:
  source:
    multi-database-enabled: true
    allowed:
      - catalog: internal
        databases: [db_a, db_b, db_c]
        # 可选，预先允许同前缀的新业务库
        # database-prefixes: [biz_]
```

开关可通过 `GRAPH_SOURCE_MULTI_DATABASE_ENABLED` 设置。开启时必须设置非空的 `graph.source.allowed`。精确库名和字面前缀取并集，不支持通配符、空前缀和系统库。只使用字母或下划线开头、其后为字母数字下划线的标识符，按实际大小写填写。范围变化需要更新配置并重启各实例。只给范围内的新库授权后，刷新目录即可使用。

## 3. 建图与验证

在“模型与映射”选择“从表添加顶点”，选 Catalog、库和表，再选身份键和属性。两个顶点可来自不同库，边可单独选择第三个库。切换后重新选择表和字段。确认差异并发布。也可直接运行以下脚本，已开启认证时先通过环境提供 `GRAPH_HTTP_USER`、`GRAPH_HTTP_PASSWORD`。

```sh
export ONTOGRAPH_URL=http://127.0.0.1:8080
python3 examples/multi-database/verify.py
```

脚本使用 `expectedVersion=0` 创建图，已存在时仅核对相同的版本 1 与完整映射。预期返回 `{"version":1,"columns":["originName","targetName"],"rows":[["A","B"]],"truncated":false}`。可用 `DB_A`、`DB_B`、`DB_C` 和 `GRAPH_NAME` 覆盖演示名称。REST 和 Bolt 使用相同的 Cypher，Bolt 会话的 database 填图名。

```cypher
MATCH (a:Origin)-[r:LINKS]->(b:Target)
RETURN a.name AS originName, b.name AS targetName
```

## 4. 接口变更

- 目录前缀为 `/workbench/api/catalog`。GET `/catalogs`、`/databases?catalog=internal` 返回 `items` 与 `nextCursor`。GET `/tables?catalog=internal&database=db_b` 和 `/tables/entity/columns?catalog=internal&database=db_b` 仍返回数组。表列表通过 `X-Ontograph-Next-Cursor` 续页。三个列表支持字面前缀 `search`、`limit`（默认 20，最大 100）和 `cursor`。切换来源或前缀后从首页重新请求。
- 表和列目录请求都必须传 `catalog` 和 `database`。发布时每一项映射均须指定完整来源，首次创建使用 `expectedVersion=0`，更新使用当前版本号。查询参数不能覆盖物理来源。
- [发布及回滚](schema-versions.md)后按版本和原位置回读。回执丢失先回读，保持相同图名和版本前提。平台为每个映射版本使用独立图名，查询时核对已绑定版本和截断标记。失败时保留原绑定。
- 错误包括 400 `INVALID_SCHEMA` 或 `UNSUPPORTED_SOURCE_SCOPE`、403 `SOURCE_ACCESS_DENIED`、409 `MAPPING_FORMAT_NOT_READY` 或 `VERSION_CONFLICT`、502 `DORIS_ERROR`、504 `QUERY_TIMEOUT`。确认门槛、刷新旧页面或核对授权，禁止删字段重试。
- 多库模式会额外核对读取权限，普通 HTTP/Bolt 查询在读取图时按已发布映射合并零行投影。跨 Catalog 还会检查 Catalog 身份。授权检查使用现有业务额度，单独统计 `source_access`。失权可能使整张相关图暂不可读，独立的其他图不受该授权影响。以 Doris 对当前连接实际生效为准，已经交付的结果无法撤回。离线备份仅交由受信任的维护人员处理。

## 5. 首批 JDBC Catalog

本机验证范围为 Doris 4.1.5、MySQL 8.0.34 和 Connector/J 8.3.0。由管理员先按 [Doris MySQL JDBC Catalog 说明](https://doris.apache.org/docs/4.x/lakehouse/catalogs/jdbc-mysql-catalog/)挂载并核实驱动、来源、上游账号及权限。用 `SHOW CATALOGS` 核实名称、类型和 ID。给服务账号授予所需的 `SELECT_PRIV`，例如 `GRANT SELECT_PRIV ON crm_mysql.crm.* TO 'og_reader';`。在上例 allowed 列表追加以下一项，将 12345 换成实际 CatalogId。

```yaml
      - catalog: crm_mysql
        connector: jdbc-mysql
        catalog-id: 12345
        databases: [crm]
```

当 `crm.entity` 存在同名示例行时，可运行 `GRAPH_NAME=external-demo TARGET_CATALOG=crm_mysql DB_B=crm python3 examples/multi-database/verify.py`。程序校验 JDBC 类型及指定 ID，具体驱动和上游数据库类型仍须部署方核实。重建同名 Catalog 后需重新核实 ID。上游结构变化应先由管理员在 Doris 刷新对应元数据并验证读权，再刷新工作台。每张图最多一个外部 Catalog，可与 internal 联接。未开放其他连接器和多个外部 Catalog 组合。外部目录单次 SHOW 最多观察 10000 项，超出请缩小前缀。跨来源多条 SQL 不保证一致快照。

## 6. 迁移与回退

含三段位置的快照要求目标支持 `qualified-source-v1`，即使来源只出现在历史或未发布草稿中也一样。三段信息已随正文参与摘要。按[导入准入](snapshot-import-admission.md)运行 import-review 和确认导入，确认列表包含全部所需能力。新 FILE 目标在冻结期间写入多库门槛，共享库须先启用。首个带位置的 WCC 作业将独立目录标记提升为 v2。

提高门槛前且未写入新格式时可以切回旧包。提升后优先回退至仍支持新格式的版本。必须回旧版时先冻结和完整备份，再恢复启用前的元数据、作业与配置并核对期间的业务绑定。禁止手工降低门槛。关闭多库开关不会将新图降级为默认库查询。
