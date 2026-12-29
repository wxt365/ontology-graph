# 用 Modern 示例做图分析

先完成[快速开始](../../README.md#快速开始)，确认 `modern` 已发布，版本为 1。下面用同一组人和软件回答五个问题。前四个例子只用原来的四张表，最后一个例子另建成本视图和一张图。

| 想知道什么 | 入口 | 预期结果 |
| --- | --- | --- |
| 从 Marko 出发，两跳内能到哪儿 | [影响范围](#两跳内能到哪儿) | 含起点共 5 个点 |
| Marko 和 Josh 创建的软件有多相似 | [共同邻居](#两人创建的软件有多相似) | 交集 1，并集 2，Jaccard 为 0.5 |
| 三个人之间的认识关系是否成环 | [依赖判环](#认识关系是否成环) | 无环，有拓扑序 |
| 忽略方向，哪些人和软件连在一起 | [弱连通分量](#哪些点属于同一组) | 6 个点属于同一组 |
| 给关系指定成本后，怎样按成本选路 | [非负权最短路径](#怎样按成本选路) | Marko 到 Vadas 的成本为 0.5 |

## 先取得节点身份

在工作台选择 `modern`，进入 **Cypher 查询**，执行以下语句，切到 **实例图**。返回整个顶点才能在画布选点。切到 **原始 JSON** 可以查看 `elementId`。

```cypher
MATCH (n) RETURN n LIMIT 20
```

| 人员 | 源表 ID | 本例的 elementId |
| --- | --- | --- |
| marko | v1 | `bW9kZXJu/v:person:djE` |
| vadas | v2 | `bW9kZXJu/v:person:djI` |
| josh | v4 | `bW9kZXJu/v:person:djQ` |

换图后重新查询端点。即使源表相同，另一张图也有自己的身份。映射重新发布后先核对关系、键和属性，再按实际版本填写 `mappingVersion`。

以下命令在同一个终端执行，假定本机默认端口且未开启 HTTP 认证。已配置认证时给每条 curl 加上 `-u "$GRAPH_HTTP_USER"`，按提示输入服务密码。也可以在工作台将 `cypher` 的内容粘进编辑器，把 `parameters` 的值（含外层 `options`）粘进参数区。

```sh
base=http://127.0.0.1:8080
curl -sS "$base/graphs/modern/schema"
```

## 两跳内能到哪儿

```sh
curl -sS "$base/graphs/modern/query" -H 'Content-Type: application/json' --data '{
  "cypher": "CALL algo.reachability($options)",
  "parameters": {"options": {
    "mappingVersion": 1,
    "sources": [{"elementId": "bW9kZXJu/v:person:djE"}],
    "direction": "OUT", "relationshipTypes": ["knows", "created"], "maxHops": 2
  }}
}'
```

第 0 跳是 marko，第 1 跳为 vadas、josh、lop，第 2 跳新增 ripple。即使经 josh 也能到达 lop，结果仍只保留 lop 的最近距离 1。要比较多个来源，在 `sources` 中加入更多端点。详见[多起点影响范围](multi-source-reachability.md)。

## 两人创建的软件有多相似

```sh
curl -sS "$base/graphs/modern/query" -H 'Content-Type: application/json' --data '{
  "cypher": "CALL algo.jaccard($options)",
  "parameters": {"options": {
    "mappingVersion": 1,
    "pairs": [{
      "left": {"elementId": "bW9kZXJu/v:person:djE"},
      "right": {"elementId": "bW9kZXJu/v:person:djQ"}
    }],
    "relationshipTypes": ["created"], "direction": "OUT"
  }}
}'
```

marko 创建了 lop，josh 创建了 lop 和 ripple。两人共同创建 1 款，合计涉及 2 款。两边都没有邻居时 `jaccard` 返回 `null`。

## 认识关系是否成环

```sh
curl -sS "$base/graphs/modern/query" -H 'Content-Type: application/json' --data '{
  "cypher": "CALL algo.cycleDetection($options)",
  "parameters": {"options": {
    "mappingVersion": 1,
    "vertices": [
      {"elementId": "bW9kZXJu/v:person:djE"},
      {"elementId": "bW9kZXJu/v:person:djI"},
      {"elementId": "bW9kZXJu/v:person:djQ"}
    ],
    "relationshipTypes": ["knows"]
  }}
}'
```

返回 `hasCycle=false`，拓扑序中 marko 排在另外两人之前。该结论只覆盖指定三个点之间的有向边。两项局部分析均可从实例图的 **共同邻居 / Jaccard · 依赖判环** 打开。详见[局部分析](local-graph-analysis.md)。

## 哪些点属于同一组

在 **图分析作业 → 新建分析作业** 选中 `person`、`software` 和两种关系 `knows`、`created`，提交 WCC 作业。也可以用下面的单机命令。需要 Python 3 生成 UUID。

```sh
job_id=$(python3 -c 'import uuid; print(uuid.uuid4())')
job="$base/workbench/api/graphs/modern/analysis/local/$job_id"
echo "$job"
curl -sS -X PUT "$job" -H 'Content-Type: application/json' --data '{
  "mappingVersion": 1,
  "vertexLabels": ["person", "software"],
  "relationshipTypes": ["knows", "created"]
}'
```

保存打印出的作业地址。HTTP 202 表示已接收。重复执行下面的 GET 查看状态，收到 `SUCCEEDED` 后再读取结果。提交响应丢失时也应先读原地址，重新生成 UUID 会创建另一份作业。

```sh
curl -sS "$job"
```

```sh
curl -sS "$job/results?limit=100"
```

应有 6 行，所有行的分量代表相同，`componentSize` 都是 6。peter 虽然不在 marko 的出向影响范围内，但他也创建了 lop，所以忽略方向后仍属于同一组。大图需按 `nextAfter` 读到末页，详见[分页、恢复与导出](asynchronous-wcc.md)。

## 怎样按成本选路

Modern 原表的 `weight` 是 DOUBLE，加权过程只接受整数或受支持的 DECIMAL。在**独立示例库**用有建视图权限的账号执行下面的 SQL，并确保服务账号能读取视图及列信息。示例只演示精确成本字段的映射，真实业务需确定成本单位和精度，不能用四舍五入恢复原本丢失的精度。

```sql
CREATE VIEW weighted_knows AS
SELECT edge_id, source_id, target_id, CAST(weight AS DECIMAL(10,2)) AS cost
FROM knows;
```

另建 `costdemo`，保留 `modern` 原有映射。若图已存在，先查看当前版本和映射，不要移除创建条件。

```sh
# 将两处 graph_demo 替换为建表时使用的数据库名。
curl -sS -X PUT "$base/graphs/costdemo/schema?expectedVersion=0" \
  -H 'Content-Type: application/json' --data '{
  "vertices": {
    "person": {"catalog":"internal","database":"graph_demo","table":"people","id":"person_id","properties":{"name":"full_name"}}
  },
  "edges": {
    "weighted": {"catalog":"internal","database":"graph_demo","table":"weighted_knows","id":"edge_id","from":"person","to":"person",
                 "src":"source_id","dst":"target_id","properties":{"cost":"cost"}}
  }
}'
```

在 `costdemo` 查询人员并确认端点。下面的身份仅适用于该图。

```sh
curl -sS "$base/graphs/costdemo/query" -H 'Content-Type: application/json' \
  --data '{"cypher":"MATCH (p:person) RETURN p LIMIT 20","parameters":{}}'
```

```sh
curl -sS "$base/graphs/costdemo/query" -H 'Content-Type: application/json' --data '{
  "cypher": "CALL algo.weightedShortestPath($options)",
  "parameters": {"options": {
    "mappingVersion": 1,
    "source": {"elementId":"Y29zdGRlbW8/v:person:djE"},
    "target": {"elementId":"Y29zdGRlbW8/v:person:djI"},
    "relationshipType":"weighted", "direction":"OUT", "weightProperty":"cost"
  }}
}'
```

返回 `found=true`、`totalCost="0.5"`。保持两端不变，改用 `IN` 后不可达，路径和成本均为 `null`。成本以十进制字符串返回。详见[加权路径及资产保存](weighted-shortest-path.md)。

## 换成业务数据前

- 先按[从表建立映射](source-mapping-builder.md)确定点、边和原生键，再做[数据质量检查](data-quality.md)。能发布映射不保证源数据中没有重复身份或悬空边。
- 影响范围、共同邻居和判环共享在线查询额度。加权路径还要在请求内读取完整的有界投影。先按[资源预算](resource-budgets.md)核对范围和超限响应。
- WCC 使用独立作业池，仍与在线查询共享 Doris 资源。单机默认把作业保存在 `.ontograph/schemas-analysis/local`，备份元数据时还需单独保留作业目录。多条 SQL 不提供统一时点快照。
