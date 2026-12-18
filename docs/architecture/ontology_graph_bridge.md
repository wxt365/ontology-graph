# Ontology-Graph-Bridge（本体图查询与推理服务）架构与落地设计方案

> 本文为早期规划，包含尚未实现的本体、多副本、缓存与推理设想。当前研发范围仅包含 Doris 上的 Vertex、Edge、Property 只读引擎；实际完成情况以[开发状态](../project/project-status.md)和 [README](../../README.md) 为准。

> 当前优先补齐核心功能，已核实的范围与剩余工作见[研发清单](implementation-plan.md)。本体/租户等已排除内容不计入当前交付，长时间负载和 FE 切换验收按用户要求暂缓。

> **目标定位**：面向企业级本体平台（支持对象 Object、属性 Property、关系 Link、操作 Action 及本体 ↔ Apache Doris 结构化映射）的**高可用分布式图查询与图推理组件**。在应用层吸收 PuppyGraph 的“零 ETL 虚拟图映射、谓词/属性下推、逐层扩展防爆炸、状态/只读分离”设计理念，依托 Apache Doris 算力与本体元数据，实现**工程可用、安全可控、可演进**的生产落地。

---

## 一、 核心设计理念（吸收 PuppyGraph 优势 + 贴合本体与 Doris）

**执行后端只支持 Apache Doris。** 通用性体现在 Vertex、Edge、Property 的映射及查询语义。规划器可以直接使用 Doris 专有函数、优化器和表布局。当前以 Doris 4.1.5 为实测基线。单一标签内按点或边身份去重时，编译为 `MULTI_DISTINCT_COUNT(id)`；跨标签查询按标签与 ID 联合去重。

1. **零 ETL 虚拟图映射（Single Source of Truth）**
   * 不将 Doris 全量数据重复导入独立图库；直接消费本体平台的“对象/关系 ↔ Doris 表/视图映射”元数据，动态构建属性图视图（点 Vertex、边 Edge、点/边属性 Property）。
   * 本体映射配置作为单一事实来源，自动编译为图 Schema，避免人工维护两套割裂模型。
2. **只读图查询与本体 Action 严格分离**
   * 图查询层专注于**多跳遍历、路径查找、子图检索与规则/路径推理**，保持查询只读与幂等。
   * 涉及状态变更、业务处置、数据写回的动作，统一交由本体平台的 **Action** 引擎执行；查询结果携带标准对象标识（`objectType` + `id`），方便上层无缝衔接 Action。
3. **双模执行与防爆炸护栏（可用性第一）**
   * **短跳数（1~3 跳）**：优先编译为参数化 Doris SQL（显式 `JOIN` + 谓词/投影下推），充分利用 Doris MPP 向量化执行能力。
   * **深跳数/变长路径（如 `*1..5`）或规则/条件推理**：采用**逐层 Frontier 迭代扩展**（分批绑定 ID、去环、过滤、早停）替代易失控的巨型嵌套 `JOIN` 或部分 Doris 版本的递归 CTE 风险。
   * 强制执行**最大跳数、单跳/总 Frontier 节点上限、最大返回条数、单次查询超时、并发限流与熔断降级**，杜绝“一条长尾图查询打垮 Doris 或打爆组件内存”。
4. **控制面无状态化 + 分布式容错**
   * 元数据编译、Cypher 解析、SQL/Frontier 规划、结果组装全部设计为**无状态服务**，支持多副本水平扩缩容与滚动发布；通过 `schemaVersion` 保证多实例元数据视图一致。

---

## 二、 总体系统架构

```text
+-----------------------------------------------------------------------+
|                         上层调用方                                      |
|   本体平台前端/后端  |  BI / 分析应用  |  AI Agent / 推理编排服务        |
+-----------------------------------+-----------------------------------+
                                    | REST / gRPC / Cypher API
                                    v
+-----------------------------------------------------------------------+
|              Ontology-Graph-Bridge（无状态分布式集群）                |
|                                                                       |
|  +-----------------------+  +--------------------------------------+  |
|  |   接入与治理层         |  |   本体图元数据编译器                  |  |
|  | - 认证/租户/权限透传   |  | - 读取 Object/Link/Mapping 元数据    |  |
|  | - 限流/超时/熔断/降级  |  | - 编译 Vertex/Edge/Property/Filter   |  |
|  | - schemaVersion 校验  |  | - 变更事件推送 + 本地只读缓存         |  |
|  +-----------+-----------+  +------------------+-------------------+  |
|              |                                 |                      |
|              v                                 v                      |
|  +-------------------------------------------------------------------+  |
|  |              查询解析与自适应执行规划器 (Planner)                 |  |
|  | - ANTLR4 openCypher 子集解析 -> 逻辑图计划 (Logical Graph Plan)  |  |
|  | - 语义校验（标签、边方向、属性、跳数上限）                        |  |
|  | - 路由决策：                                                      |  |
|  |    * 1~3 跳固定路径 -> 1-Shot Doris 参数化 SQL 下推               |  |
|  |    * 变长/深跳/推理 -> Frontier 分层迭代执行器                    |  |
|  +-----------+-----------------------------------+-------------------+  |
|              |                                   |                    |
|              v                                   v                    |
|  +---------------------------+     +-------------------------------+  |
|  | 1-Shot SQL 执行器         |     | Frontier 迭代与推理编排器      |  |
|  | - 谓词/投影下推           |     | - 分批 ID 查询（如 1000/批）   |  |
|  | - 绑定变量防注入          |     | - 去环/剪枝/早停/截断标记      |  |
|  | - 结果组装为点/边/路径    |     | - 派生边/规则过滤/Action 关联  |  |
|  +-------------+-------------+     +---------------+---------------+  |
|                |                                   |                  |
+----------------|-----------------------------------|------------------+
                 | JDBC 连接池（独立隔离）            | 可选：Redis 缓存
                 v                                   v
+-----------------------------------+  +---------------------------------+
|         Apache Doris 集群         |  |     分布式缓存 (Redis)        |
| - 业务底表 / 派生视图 / 物化视图   |  | - 热点子图/路径结果缓存       |
| - 分桶/排序键优化 Join 与扫描      |  | - 元数据版本号/分布式限流辅助 |
+-----------------------------------+  +---------------------------------+
```

---

## 三、 本体模型 ↔ 属性图 ↔ Doris 映射规范

### 1. 概念映射对照

| 本体层概念 | 属性图概念 | Doris 映射方式 | 工程注意事项 |
| :--- | :--- | :--- | :--- |
| **对象类型（Object Type）** | **点标签（Vertex Label）** | 映射至 Doris 表或 `v_ont_*` 视图 | 同一对象类型若按业务状态拆多张表，可通过视图 `UNION ALL` 或多源映射合并 |
| **多态/分类/接口** | 共享标签 / 联合映射 | 统一视图或公共属性投影 | 明确公共字段与特有字段，避免空指针或类型不一致 |
| **对象属性（Property）** | **点属性（Vertex Property）** | 映射至表/视图列或安全表达式 | 严格校验字段类型（`BIGINT`、`STRING`、`DOUBLE`、`DATETIME` 等） |
| **关系（Link）** | **边标签（Edge Label，有向）** | 关联表、事实表、外键列或派生边视图 | 必须明确 `fromLabel`、`fromColumns`、`toLabel`、`toColumns` 及方向 |
| **关系属性（Link Property）** | **边属性（Edge Property）** | 关联表/视图上的属性列 | 如权重、时间、通道、带宽、置信度等 |
| **派生关系 / 规则边** | 派生边标签 | Doris 视图 / 物化视图 / 定时物化表 | 将高频稳定的“推理关系”物化到 Doris，降低实时遍历复杂度 |
| **操作（Action）** | 不映射为边 | 本体 Action 服务 / 规则编排层 | 作为查询后的动作建议/执行入口，不混入图遍历 |

### 2. 元数据契约定义（JSON Schema 示例）

建议由本体平台在发布/变更本体映射时自动生成并推送该配置：

```json
{
  "schemaVersion": "v2026.12.08.001",
  "tenantId": "default",
  "guardrails": {
    "maxHopLimit": 5,
    "maxFrontierNodesPerHop": 5000,
    "maxTotalVisitedNodes": 20000,
    "maxReturnedPaths": 500,
    "queryTimeoutMs": 5000,
    "batchIdSize": 1000
  },
  "dataSource": {
    "name": "doris_prod",
    "jdbcUrl": "jdbc:mysql://doris-fe:9030/ontology_dw?useServerPrepStmts=false&characterEncoding=utf8",
    "username": "ont_graph_reader",
    "passwordRef": "secret://doris/ont_graph_reader",
    "pool": {
      "maximumPoolSize": 32,
      "minimumIdle": 8,
      "connectionTimeoutMs": 2000,
      "validationTimeoutMs": 1000
    }
  },
  "vertices": [
    {
      "label": "Equipment",
      "objectType": "equipment",
      "source": "v_ont_equipment",
      "idColumns": ["equip_id"],
      "idSeparator": "::",
      "baseFilterSql": "deleted_flag = 0",
      "properties": {
        "id": { "column": "equip_id", "type": "STRING", "filterable": true, "returnable": true },
        "name": { "column": "equip_name", "type": "STRING", "filterable": true, "returnable": true },
        "typeCode": { "column": "equip_type", "type": "STRING", "filterable": true, "returnable": true },
        "riskLevel": { "column": "risk_level", "type": "INT", "filterable": true, "returnable": true },
        "orgId": { "column": "org_id", "type": "STRING", "filterable": true, "returnable": true }
      }
    }
  ],
  "edges": [
    {
      "label": "CONNECTED_TO",
      "linkType": "equip_connection",
      "source": "v_ont_equip_link",
      "edgeIdColumns": ["link_id"],
      "fromVertexLabel": "Equipment",
      "fromColumns": ["src_equip_id"],
      "toVertexLabel": "Equipment",
      "toColumns": ["dst_equip_id"],
      "directed": true,
      "baseFilterSql": "link_status = 'ACTIVE'",
      "properties": {
        "linkType": { "column": "conn_type", "type": "STRING", "filterable": true, "returnable": true },
        "weight": { "column": "risk_weight", "type": "DOUBLE", "filterable": true, "returnable": true }
      }
    }
  ]
}
```

---

## 四、 查询语言子集与转译执行引擎设计

### 1. 支持的 openCypher 实用子集
初期不追求实现全量 Cypher 规范，优先覆盖高价值、可安全编译的子集：
* `MATCH`：单点、多段固定跳数（如 `(a)-[r1]->(b)-[r2]->(c)`）、变长跳数（如 `-[r*1..4]->` 或 `-[r*1..4]-` 无向/双向展开）。
* `WHERE`：点/边属性等值、范围（`>`、`>=`、`<`、`<=`）、`IN`、空值判断及逻辑组合（`AND`、`OR`、`NOT`）。
* `RETURN`：指定点/边属性、路径节点/边、别名（`AS`）、`DISTINCT`、`ORDER BY`、`LIMIT`、`SKIP`。
* 聚合与统计基础支持：`COUNT`、`SUM`、`AVG`、`MIN`、`MAX`、`GROUP BY`（隐式按非聚合列分组）。

### 2. 模式一：固定 1~3 跳 → 1-Shot 参数化 Doris SQL
当路径跳数固定且在阈值内（默认 $\le 3$ 跳），且无复杂环路/规则过滤时，直接生成单条参数化 SQL 下推 Doris：

* **转译要点**：
  1. **属性名映射与防注入**：将 Cypher 中的 `n.riskLevel` 映射为 `t0.risk_level`，所有字面量参数走 JDBC `PreparedStatement` 绑定，禁止字符串拼接用户输入。
  2. **谓词提前下推**：起点、终点及各中间跳节点的过滤条件尽早下推到对应子查询/派生表，减少 Join 前的数据量。
  3. **显式列投影**：仅查询 `RETURN` 和 `WHERE`/`ORDER BY` 引用的列，避免 `SELECT *`。
  4. **强制 `LIMIT` 兜底**：若查询未写 `LIMIT`，自动补齐配置的上限；当前默认100,000行，通过 `graph.query.max-result-rows` 调整。

### 3. 模式二：变长路径 / 深跳数 / 图推理 → 逐层 Frontier 迭代执行
当出现 `*1..4`、跨多跳连通/影响扩散或需要结合本体规则做条件过滤时，采用**逐层扩展（BFS Frontier）**：

```text
第 0 跳（Seed 节点查询）
  └─ 根据起点标签与过滤条件查出 Seed ID 集合 F_0（去重，截断至 maxFrontierNodesPerHop）

循环 hop = 1 .. maxHop（且 F_{hop-1} 非空，未触发超时/总数上限）
  ├─ 将 F_{hop-1} 按 batchIdSize（如 1000）切分为多个批次
  ├─ 并发/顺序查询对应 Edge 表（按 fromColumns IN (...) 或双向条件），拉取下一跳边与邻接点 ID
  ├─ 执行“路径去环（Cycle Check）”：若目标节点已在当前路径中出现，丢弃该延伸分支（除非明确允许环路）
  ├─ 执行“属性/规则过滤”：按本体规则或边/点过滤条件筛选有效邻接点与边
  ├─ 累积已访问节点数与已命中路径数；达到上限时设置 `truncated = true` 并提前停止
  └─ 生成下一层前沿集合 F_hop

结果组装与推理输出
  └─ 回填所需点/边属性（批量 IN 查询补全），组装节点列表、边列表、路径列表及推理说明
```

> **为什么不用递归 CTE 作为唯一方案？**
> 在多跳图查询中，环路控制、每层动态规则剪枝、单层节点数截断、超时中断以及分批 SQL 大小控制，在应用层 Frontier 迭代中更容易精确掌控，也更便于针对 Doris 做单次查询耗时与内存隔离。

---

## 五、 “图推理”落地方案（路径推理 + 规则推理 + Action 联动）

在企业本体平台中，“图推理”建议拆为三类能力协同实现，而不是依赖单一黑盒推理机：

1. **结构与路径推理（Graph Traversal Reasoning）**
   * 解决“谁影响谁、链路如何传导、两点之间存在哪些关联路径、某节点 N 跳内受影响范围”等问题。
   * 由 Cypher 1-Shot SQL 或 Frontier 引擎完成，输出**证据子图（Evidence Subgraph）**与**路径链路**。
2. **规则与派生关系推理（Rule & Derived Link Reasoning）**
   * **静态/稳定规则**：如“若设备 A 与设备 B 同属同一核心链路且存在告警事件，则存在 `POTENTIAL_IMPACT` 派生关系”。建议在 Doris 中通过视图/物化视图或定时加工生成派生关系表，并在本体映射中注册为独立 Edge Label。
   * **动态/上下文规则**：结合当前查询传入的阈值、时间窗口或本体属性条件，在 Frontier 扩展或结果过滤阶段应用规则表达式（如风险分值累计、关键节点阻断判断）。
3. **推理到行动的闭环（Reasoning → Action）**
   * 推理完成后，组件在响应结构中附带命中实体与关系的关键标识（`objectType`、`id`、风险/推理依据），由本体平台或 Agent 根据本体 **Action** 定义决定可执行的动作（如隔离、派单、告警升级、状态流转），保持读写职责清晰。

---

## 六、 生产可用性保障体系（HA、性能、治理与可观测性）

### 1. 高可用与容错机制
* **多副本无状态部署**：在 K8s 中部署 $\ge 2$ 副本，配置 Readiness / Liveness 探针与优雅停机（`SIGTERM` 停止接收新请求，等待在途查询完成或超时后退出）。
* **元数据热更新与版本一致**：
  * 本体映射变更时发布新 `schemaVersion`；查询节点通过消息通知/定时轮询拉取最新映射，内存中原子切换引用。
  * 响应体携带 `schemaVersion`，支持灰度验证与快速回滚。
* **多级保护护栏（防雪崩/防 OOM）**：
  * **请求级**：接口并发限流（令牌桶/信号量）、单查询超时控制（如 `5s`），超时立即取消 JDBC `Statement` 并释放连接。
  * **图遍历级**：强制 `maxHopLimit`、`maxFrontierNodesPerHop`、`maxTotalVisitedNodes`、`maxReturnedPaths`，触发截断时明确返回 `truncated: true` 与截断原因，而不是默默返回残缺数据或直接报错崩溃。
  * **数据源级**：独立 HikariCP 连接池隔离图查询流量，避免拖垮本体常规读写或 Doris 数仓主业务。

### 2. Doris 侧协同优化建议

对于高频的沿边扩展，先用 `EXPLAIN` 核对点表和边表的扫描、过滤及 Join 分布方式。在多 BE 环境中用 Query Profile 比较数据交换量、各算子耗时和峰值内存，再决定是否为特定方向的遍历调整分桶、配置 Colocate Group 或建立物化视图。计划中出现某一算子只证明该执行路径被选中，性能收益需要在代表性数据上测量。
* **视图与主键规范**：为映射视图/表保证主键非空与唯一；点 ID 与边起止 ID 保持一致的数据类型，避免隐式类型转换。
* **分桶与排序键对齐**：高频关联字段（如 `src_id`、`dst_id`、`equip_id`）尽量纳入 Doris 分桶键或前缀排序键，减少跨 BE 节点数据搬运。
* **合理使用物化视图/汇总表**：针对高频多跳查询的固定前缀或高频派生关系，提前在 Doris 建立物化视图或预计算宽表/边表。

### 3. 可观测性与排错能力
* **全链路追踪与审计日志**：记录 `traceId`、`tenantId`、`schemaVersion`、原始 Cypher/查询请求、路由模式（`SQL_1SHOT` / `FRONTIER`）、实际执行 SQL/批次数、耗时明细、返回条数与是否截断。
* **核心监控指标（Prometheus/Metrics）**：
  * 查询量（QPS）、成功率、超时率、截断率；
  * 查询延迟分位数（P50 / P95 / P99），按 `1-Shot SQL` 与 `Frontier` 分维度统计；
  * Doris 连接池活跃数/等待数、缓存命中率、JVM 堆内存与 GC 停顿。

---

## 七、 分阶段实施路线图

### Phase 1：单节点查询服务与图工作台首版

原查询服务 MVP 的工期估算为 1～2 周，含工作台的阶段总工期待评估。
* **范围**：完成本体映射编译器（JSON 配置加载与校验）、ANTLR4 Cypher 基础子集解析（`MATCH`、`WHERE`、`RETURN`、`LIMIT`）、1~3 跳参数化 Doris SQL 生成、基础权限校验与超时/行数护栏。
* **交付物**：可独立部署的查询服务、核心映射契约、单元测试与集成测试。
* **验收标准**：典型点边查询与 1~3 跳路径查询结果准确，单查询超时可控，无 SQL 注入风险。

阶段 1 同时交付与查询服务同部署的图工作台首版，包括模型设计与 Doris 映射、Query UI 和 Dashboard。单节点验收从保存草稿、校验并发布映射开始，在 Query UI 执行参数化查询并探索结果，再将保存的查询修订用于看板卡片。重新打开看板后，核对卡片引用的修订、参数及刷新结果。异常与恢复按[工作台首版验收场景](graph-workbench-design.md#完整功能验收场景)逐项记录。

2026-12-11 阶段 1 功能收口及证据见[MVP 验收矩阵](../testing/mvp-acceptance.md)，不包含下列阶段 2 或生产稳定性验收。

### Phase 2：跨主机高可用与容量验收
* **范围**：跨节点元数据一致性、工作台与 Bolt 路由、节点排空、存量数据迁移及故障恢复。既有 Frontier、指标和慢查询日志纳入双节点回归。阶段 2 采用关闭跨节点共享缓存的部署。
* **交付物**：可按需增加实例的多节点查询服务、迁移与回退流程、容量和故障演练报告及告警规则。原 2～3 周为早期估算，按当前[分批开发设计](phase-2-ha.md)重新估时。
* **验收标准**：模拟多跳与高并发场景下，服务内存平稳、Doris 负载可控。滚动升级期间健康节点持续接收新请求，计划退出节点处理在途请求。节点意外退出单独验证。[阶段 2 高可用验收场景](query-acceleration.md#阶段-2-高可用验收)

### Phase 3：图算法与关系分析

* **范围**：按 3A～3D 逐批完善局部关系分析、非负权最短路径、有界相似度或依赖判环，以及具备输入投影和作业设施后的全图分析。
* **交付物**：每批的输入输出合同、算法或查询模板、工作台与查询资产接入范围、正确性及资源预算验证记录。3A 已有多起点影响范围和聚合模板，容量验证继续推进。
* **验收标准**：每批用独立参考结果核对语义，验证取消、超预算和输出完整性，再按目标数据分布记录容量。具体范围与顺序见[阶段三设计](graph-algorithm-scope.md)。

早期路线图中的图推理、Action 联动保留为远期设想，后续按独立需求评审。

---

## 八、 建议的项目目录结构（Java / Spring Boot 示例）

```text
ontogloy-graph/
├── docs/                                  # 映射、查询子集、执行与工作台合同
├── src/main/antlr4/org/ontograph/parser/
│   └── Cypher.g4                          # 受限Cypher语法，生成到parser包
├── src/main/java/org/ontograph/
│   ├── GraphServer.java                   # Spring Boot入口，扫描全部子包
│   ├── api/                               # REST、请求/响应、工作台静态入口
│   │   └── execution/                     # HTTP执行账本与取消状态
│   ├── security/                          # HTTP认证与运维访问边界
│   ├── bolt/                              # 官方Neo4j Bolt模块适配
│   ├── metadata/                          # 映射校验、持久化、版本与Doris目录
│   ├── model/                             # 点、边、路径快照及原生复合键
│   ├── parser/                            # 语法解析、参数名提取与解析预算
│   ├── planner/                           # 语义绑定、SQL/Frontier/BFS计划选择
│   ├── executor/
│   │   ├── QueryCancellation.java         # 请求级取消和资源关闭作用域
│   │   ├── sql/                           # 参数化SQL执行、键/邻接SQL与结果装配
│   │   └── frontier/                      # 逐层遍历、BFS及对应预算
│   ├── service/                           # GraphService，统一额度、连接池与编排
│   ├── quality/                           # 显式数据质量计划与报告
│   ├── exploration/                       # 身份定位、邻居分页与画布两点路径
│   ├── workbench/                         # 草稿、模型、发布、查询资产和看板
│   └── observability/                     # Metrics、阶段观测、诊断摘要与健康检查
└── src/test/java/org/ontograph/            # 单测按职责同包；跨协议集成测试独立保留
```

以上为当前实现目录。包边界与迁移说明见[后端包结构](backend-packages.md)。早期示例中的 `reasoning`、`cache` 尚无对应实现，不预建空包；当前安全模块也不包含租户或本体权限。业务点边属性仍仅存于 Doris。
