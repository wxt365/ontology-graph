# 复合身份键与发布校验

更新日期：2026-12-10。REST、Bolt 与 CLI 共用键映射及查询执行；只支持 Doris。

## 映射合同

单列 `id`、`src`、`dst` 继续可用。每个角色也可以改用 `idColumns`、`srcColumns`、`dstColumns` 数组；同一角色只能选一种形式，数组包含 1～8 个合法且不重复的物理列名，重复列按大小写不敏感判断。不同角色可以分别选择单列或数组形式。单元素数组与原单键的身份及查询行为一致。

完整示例：[映射 JSON](../../examples/composite/schema.json)、[Doris 建表和数据](../../examples/composite/schema.sql)。例如，Person 的身份为 `[site, local_id]`，KNOWS 的源端依次使用 `[source_site, source_id]`，目标端依次使用 `[target_site, target_id]`。键数组顺序属于映射合同，不能只因列集合相同就交换顺序。

发布前校验如下：

- 顶点和边 ID 的每个分量仅允许整数、DECIMAL、CHAR/VARCHAR/STRING；不接受浮点、日期时间、布尔及复杂类型。
- 边端点的分量数、顺序及逐位置 COLUMN_TYPE 必须与对应顶点 ID 一致；身份子标签的键也必须与主标签逐位置一致。
- 表、视图和每个映射列必须存在。失败不替换映射文件，不递增版本。
- 发布只读取元数据，键完整性、唯一性、悬空端点和身份子集仍由源数据保证，可用[质量检查](data-quality.md)显式扫描。

更改键列、顺序、类型或身份标签属于身份合同变更，需要调用方一起评估。当前不提供键映射迁移；重启从本地文件加载时执行结构校验，不自动重新验证全部 Doris 列元数据。

## 查询与身份

键列需要声明为 properties 才能作为 Cypher 属性引用。复合键不新增 Cypher 元组字面量，使用现有属性条件筛选：

```cypher
MATCH p=(a:Person {site:$site,localId:$id})-[r:KNOWS*1..3]->(b:Person)
RETURN p,r,b.site,b.localId
```

最短路径端点允许一个或多个等值属性，组合条件必须恰好匹配一行；重复属性、未知属性或匹配歧义会被拒绝：

```cypher
MATCH (a:Person {site:$fromSite,localId:$fromId}),
      (b:Person {site:$toSite,localId:$toId}),
      p=shortestPath((a)-[:KNOWS*]->(b))
RETURN p,length(p),nodes(p),relationships(p)
```

固定 SQL、共享变量、候选回连、邻接、属性回填、列表规则和质量关联均按完整原生分量比较。Frontier 与 BFS 内部保存有序分量，JDBC 按行、按分量绑定；既不将大整数转为 double，也不将拼接字符串用于原生联接。单次批次仍以键数量计算，但每个键的全部分量计入绑定、投影及负载预算。

当前 Doris 实例不接受行值 IN，复合批次使用 `(k1=? AND k2=?) OR ...`，单键仍使用 IN；子标签成员检查使用按分量相关 EXISTS。候选和列表的 2048 列上限按实际分量数计算。短 SQL 的单类型 `COUNT(DISTINCT vertex)` 按多列计数；跨类型及路径去重使用带长度边界的内部身份编码。

单键的 elementId 编码不变。复合键的图值 `id` 为 `k1;<分量数>;<UTF-8 字节数>:<文本>...`，DECIMAL 去除无意义尾零，字符串保留原文和空串。身份不依赖 JDBC 返回的 String/BigInteger 包装类；Connector/J 对 Doris LARGEINT 可返回精确字符串。同一身份域的分量类型由发布校验固定。

复合 elementId 使用独立的 `v2:`/`e2:` 种类前缀，服务仍添加图名称隔离；它与碰巧含相同文本的旧标量键区分。驱动应将 elementId 作为不透明身份使用。复合键的原生属性值仍按既有 REST/Bolt 类型合同返回，`id` 字符串不替代业务属性。

最短路径按完整目标键分组。源键或边键为复合键时，以完整源键与完整边键的无歧义编码作为共同 MIN_BY 选择器，所有返回分量选择同一真实前驱边。等长路径仍允许任选一条，不承诺确定顺序。

## 数据质量与限制

NULL_ID 检查任一分量为 NULL；DUPLICATE_ID 只对全部分量非空的完整键分组。悬空端点和身份子集使用原生分量的 LEFT ANTI JOIN。诊断样例的复合 `id`、`source`、`target` 为按映射顺序排列的数组，数值以精确字符串展示，真正的 NULL 保留为 JSON null，例如 `{"id":["华北",null]}`。单键样例保持原标量形状。

查询不接受不完整的图身份键。扫描与邻接排除无效键，回填读到部分 NULL 或重复 ID 会失败；这不替代发布后数据质量治理。分阶段遍历仍没有跨 SQL 快照，复合键不会消除并发源数据变化带来的限制。

## 验证入口

`CompositeKeyTest` 覆盖严格结构、元数、顺序、分量边界、Unicode/分隔符、精确整数和 DECIMAL、单键兼容、原生绑定、负载及候选列预算。`MappingStoreTest` 覆盖键类型白名单及失败保持原版本。

`CompositeKeyDorisTest` 使用随机数据库并自动清理，覆盖同号不同键、平行边/环/自环、三方向独立 DFS 路径集合、固定与变长/多模式/列表规则、单键与不同元数及 DECIMAL 混合、完整键最短前驱、子标签成员、REST/Bolt 身份、发布失败和重启加载，以及部分空键/重复/悬空/身份子集的真实计数。该验证不包含持续负载、FE 重启或故障切换。
