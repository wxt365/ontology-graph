import { Component, useEffect, useRef, useState } from "react";
import { api, resource, CONTROL_TIMEOUT_MS } from "../model/client";
import type { ExecutionView } from "../model/useExecutions";
import type { ReactNode } from "react";
import { assertSummaryIdentity } from "../model/execution-summary.mjs";
import type { ExecutionSummaryData, Version } from "../model/types";

const reasons: Record<string, string> = {
  NOT_SELECTED: "未选定执行方式",
  FIXED_UP_TO_THREE_SEGMENTS:
    "固定关系段合计不超过3段，由Doris完成连接、过滤和聚合",
  VARIABLE_RELATIONSHIP: "含变长关系段，按层分批扩展Frontier",
  DEEP_FIXED_PATTERN: "固定关系段合计超过3段，按层分批扩展Frontier",
  ANCHORED_FIXED_SQL: "完整身份键已定位端点，由Doris单条SQL执行有界固定路径",
  LIST_PREDICATE: "列表量词需要路径状态，使用Frontier",
  BOUNDED_JACCARD: "有界节点对的共同邻居及Jaccard，集合计数下推Doris",
  INDUCED_DEPENDENCY_CYCLE: "完整有界诱导子图的判环及稳定拓扑排序",
  WEIGHTED_DIJKSTRA: "按非负成本使用 Dijkstra 查找最低总成本路径",
  MULTI_SOURCE_REACHABILITY: "多起点分层BFS，返回完整范围、最近距离和稳定来源",
  SHORTEST_HOPS: "按跳数寻找一条最短路径，使用BFS",
  EXPLORATION_SHORTEST_HOPS: "画布两点按跳数寻找最短路径，使用BFS",
  EXPLORATION_DIRECT_READ: "按图元素身份直读Doris",
};
const stages: Record<string, string> = {
  preparation: "前置检查",
  compile: "编译",
  acquire: "等候并借用连接",
  execute: "执行",
  normalize: "结果归一化",
  release: "关闭或归还连接",
  service: "阶段之间或已结束",
};
const shown = (value: Version | null | undefined) =>
  value == null ? "未采集" : String(value);

/** 摘要按原执行标识显式回读；失败保留上次观察，不能以空白或0冒充未发生工作。 */
function ExecutionSummaryContent({ value }: { value: ExecutionView }) {
  const [opened, setOpened] = useState(false),
    [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const [snapshot, setSnapshot] = useState<{
    value: ExecutionSummaryData;
    receivedAt: string;
  } | null>(null);
  const generation = useRef(0);
  useEffect(() => {
    generation.current++;
    setOpened(false);
    setBusy(false);
    setSnapshot(null);
    setError("");
    return () => {
      generation.current++;
    };
  }, [value.id, value.graph, value.instanceId]);
  async function read() {
    const token = ++generation.current;
    setOpened(true);
    setBusy(true);
    setError("");
    try {
      const result = await api<ExecutionSummaryData>(
        resource(value.graph, `executions/${value.id}/summary`),
        undefined,
        "GET",
        { executionInstance: value.instanceId, timeoutMs: CONTROL_TIMEOUT_MS },
      );
      if (token !== generation.current) return;
      assertSummaryIdentity(result, value);
      setSnapshot({ value: result, receivedAt: new Date().toISOString() });
    } catch (e) {
      if (token === generation.current)
        setError(
          `执行摘要不可读取：${(e as Error).message}。原执行状态不因此改变`,
        );
    } finally {
      if (token === generation.current) setBusy(false);
    }
  }
  const query = snapshot?.value.query;
  return (
    <div className="execution-summary">
      <button disabled={busy || !value.instanceId} onClick={() => void read()}>
        {opened ? "重新读取执行摘要" : "读取本次执行摘要"}
      </button>
      {opened && (
        <section className="panel" aria-label="本次查询执行摘要">
          <div className="panel-title">
            <h3>本次执行摘要</h3>
            <button
              onClick={() => {
                generation.current++;
                setOpened(false);
                setBusy(false);
              }}
            >
              收起摘要
            </button>
          </div>
          {busy && <p role="status">正在读取原执行摘要，不重新执行查询</p>}
          {error && (
            <p role="alert" className="error">
              {error}
              {snapshot ? "；以下为上次摘要，仅作对照" : ""}
            </p>
          )}
          {snapshot && (
            <p className="subtle">
              执行 {snapshot.value.execution.id} · 图{" "}
              {snapshot.value.execution.graph} · 观察状态{" "}
              {snapshot.value.execution.state} · 收到于 {snapshot.receivedAt}
            </p>
          )}
          {snapshot && snapshot.value.execution.state !== value.state && (
            <p className="notice">
              摘要读取时的状态与当前执行状态不同，请重新读取后核对。
            </p>
          )}
          {snapshot && !query && (
            <p>
              执行尚未进入查询服务，没有可用摘要；预留、过期或执行前取消不代表已发出SQL。
            </p>
          )}
          {query && (
            <>
              <p>
                <strong>
                  {query.mode === "sql"
                    ? "SQL"
                    : query.mode === "frontier"
                      ? "Frontier"
                      : query.mode === "shortest"
                        ? query.reason === "WEIGHTED_DIJKSTRA"
                          ? "Dijkstra"
                          : "BFS"
                        : query.mode === "reachability"
                          ? "多源BFS"
                          : query.mode === "similarity"
                            ? "Jaccard"
                            : query.mode === "cycle"
                              ? "依赖判环"
                              : "未选定"}
                </strong>{" "}
                · {reasons[query.reason] ?? query.reason}
              </p>
              <p>
                实际映射版本{" "}
                {String(query.schemaVersion) === "0"
                  ? "尚未选定"
                  : shown(query.schemaVersion)}{" "}
                · 执行服务状态 {query.outcome} · 当前阶段{" "}
                {stages[query.stage] ?? query.stage}
              </p>
              <div className="table-scroll">
                <table>
                  <thead>
                    <tr>
                      <th>阶段</th>
                      <th>耗时（毫秒）</th>
                    </tr>
                  </thead>
                  <tbody>
                    {Object.entries(query.stageMs)
                      .sort(
                        ([a], [b]) =>
                          Object.keys(stages).indexOf(a) -
                          Object.keys(stages).indexOf(b),
                      )
                      .map(([stage, ms]) => (
                        <tr key={stage}>
                          <td>{stages[stage] ?? stage}</td>
                          <td>{shown(ms)}</td>
                        </tr>
                      ))}
                    <tr>
                      <td>受控执行累计耗时</td>
                      <td>{shown(query.elapsedMs)}</td>
                    </tr>
                    <tr>
                      <td>属性回填SQL及读取（执行阶段子项，不重复相加）</td>
                      <td>
                        {query.backfillMs == null
                          ? query.outcome === "running"
                            ? "尚无已结束的回填SQL"
                            : "未发生"
                          : shown(query.backfillMs)}
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
              <p>
                SQL尝试 {shown(query.sqlAttempts)} · SQL调用{" "}
                {shown(query.sqlExecutions)} · JDBC读取行数{" "}
                {shown(query.jdbcRows)}
              </p>
              {Object.keys(query.work).length > 0 && (
                <p>
                  累计种子 {shown(query.work.seeds)} · 路径状态/已访问顶点{" "}
                  {shown(query.work.states)} · 扩展层次{" "}
                  {shown(query.work.layers)} · 已处理邻接记录{" "}
                  {shown(query.work.neighbors)} · 完整候选{" "}
                  {shown(query.work.candidates)}
                  {query.work.adjacency_jdbc_rows != null && (
                    <>
                      {" "}
                      · 实际邻接读取记录 {shown(
                        query.work.adjacency_jdbc_rows,
                      )}{" "}
                      · 实际邻接SQL调用 {shown(query.work.adjacency_sql_calls)}
                    </>
                  )}
                </p>
              )}
              <p className="subtle">
                SQL调用表示实际调用executeQuery，不能证明Doris已接收。JDBC行数含前置元数据、种子、邻接、候选与属性回填，不等于Doris扫描行数。编译、等连接、执行等阶段分别计时，前置检查包含进入查询服务前的工作。
              </p>
              {query.layers.length > 0 && (
                <div className="table-scroll">
                  <table aria-label="逐层邻接工作量">
                    <thead>
                      <tr>
                        <th>序号</th>
                        <th>关系段/深度</th>
                        <th>输入不同顶点</th>
                        <th>邻接SQL批次</th>
                        <th>读取记录数</th>
                        <th>记录口径</th>
                        <th>层状态</th>
                      </tr>
                    </thead>
                    <tbody>
                      {query.layers.map((layer) => (
                        <tr key={String(layer.sequence)}>
                          <td>{shown(layer.sequence)}</td>
                          <td>
                            {String(layer.segment)}/{String(layer.depth)}
                          </td>
                          <td>{shown(layer.inputVertices)}</td>
                          <td>{shown(layer.adjacencyBatches)}</td>
                          <td>{shown(layer.adjacencyRecords)}</td>
                          <td>
                            {layer.recordKind === "BFS_GROUPED_RECORDS"
                              ? query.mode === "reachability"
                                ? "不同源/目标键对"
                                : "BFS已分组记录"
                              : "边记录（保留平行边）"}
                          </td>
                          <td>
                            {layer.targetFound
                              ? "已找到目标，提前结束"
                              : layer.completed
                                ? "完成"
                                : "未完成"}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
              {String(query.omittedLayers) !== "0" && (
                <p className="notice">
                  另有 {shown(query.omittedLayers)}{" "}
                  层明细未保留，累计工作量仍保留。
                </p>
              )}
              {query.failure && (
                <p className="error" aria-label="执行失败定位">
                  失败类别 {query.failure.code} · 阶段{" "}
                  {stages[query.failure.stage] ?? query.failure.stage}
                  {query.failure.layer != null
                    ? ` · 层序号 ${shown(query.failure.layer)}`
                    : ""}
                  {query.failure.limit
                    ? ` · 限制 ${query.failure.limit.constraint} · 上限 ${shown(query.failure.limit.maximum)} · 触发时观测值 ${shown(query.failure.limit.observed)}`
                    : ""}
                </p>
              )}
              <p>
                Doris扫描行数：{shown(query.dorisScannedRows)} ·
                已关联Profile的语句数：{shown(query.profiledStatements)}
              </p>
              <p className="subtle">
                当前未采集可关联本次语句的Doris
                Profile/审计记录，不能用JDBC读取量替代扫描量。
              </p>
              {query.resultTruncated != null && (
                <p>
                  执行服务成功结果 {shown(query.returnedRows)} 行 ·{" "}
                  {query.resultTruncated
                    ? "结果达到行数上限，已截断"
                    : "结果未发生行数截断"}
                  。取消确认仍以原执行账本状态为准。
                </p>
              )}
            </>
          )}
        </section>
      )}
    </div>
  );
}

/** 诊断视图故障仅隔离当前摘要，不影响编辑器和原执行状态。 */
class SummaryBoundary extends Component<
  { children: ReactNode },
  { failed: boolean }
> {
  state = { failed: false };
  static getDerivedStateFromError() {
    return { failed: true };
  }
  render() {
    return this.state.failed ? (
      <p role="alert" className="error">
        执行摘要暂时无法显示，原执行状态不因此改变。
        <button onClick={() => this.setState({ failed: false })}>
          重新打开摘要
        </button>
      </p>
    ) : (
      this.props.children
    );
  }
}

export function ExecutionSummary({ value }: { value: ExecutionView }) {
  return (
    <SummaryBoundary key={`${value.graph}/${value.id}/${value.instanceId}`}>
      <ExecutionSummaryContent value={value} />
    </SummaryBoundary>
  );
}
