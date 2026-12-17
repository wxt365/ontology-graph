import { useEffect, useMemo, useRef, useState } from "react";
import { api, ApiError, pretty } from "../model/client";
import { useExecutions } from "../model/useExecutions";
import { executionSource } from "../model/result-export.mjs";
import {
  assertReachabilityResult,
  reachabilityCypher,
  reachabilityOptions,
  toggleReachabilitySource,
} from "../model/reachability.mjs";
import type {
  ReachabilitySource,
  ReachabilityVertex,
} from "../model/reachability.mjs";
import type {
  ExecutionSource,
  Published,
  Result,
  Version,
} from "../model/types";
import { WorkspaceDrawer } from "./WorkspaceDrawer";
import { ExecutionControl } from "./ExecutionControl";
import { ResultExport } from "./ResultExport";
import { VertexInspector } from "./VertexInspector";

const PAGE_SIZE = 100;

/** 画布只提供起点身份；结果作为独立身份表，不伪造最近来源到结果节点的业务边。 */
export function ReachabilityExplorer({
  graph,
  version,
  vertices,
  sources,
  open,
  onClose,
  onSources,
  onBusy,
  onQuery,
}: {
  graph: string;
  version: Version;
  vertices: ReachabilityVertex[];
  sources: ReachabilitySource[];
  open: boolean;
  onClose: () => void;
  onSources: (value: ReachabilitySource[]) => void;
  onBusy: (value: boolean) => void;
  onQuery?: (cypher: string, parameters: Record<string, unknown>) => void;
}) {
  const [catalog, setCatalog] = useState<Published | null>(null);
  const [catalogError, setCatalogError] = useState("");
  const [search, setSearch] = useState("");
  const [direction, setDirection] = useState("OUT"),
    [hops, setHops] = useState("3");
  const [types, setTypes] = useState<string[]>([]);
  const [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const [page, setPage] = useState(0),
    [inspected, setInspected] = useState<string | null>(null);
  const [completed, setCompleted] = useState<{
    result: Result;
    source: ExecutionSource;
    request: ReturnType<typeof reachabilityOptions>;
  } | null>(null);
  const alive = useRef(true),
    execution = useExecutions(graph);
  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
    };
  }, []);
  useEffect(() => {
    onBusy(busy);
  }, [busy, onBusy]);
  useEffect(() => {
    if (!open || catalog) return;
    let active = true;
    setCatalogError("");
    void api<Published>(
      `/graphs/${encodeURIComponent(graph)}/schema/versions/${version}`,
    )
      .then((value) => {
        if (!active) return;
        if (String(value.version) !== String(version))
          throw new Error("映射版本不一致");
        setCatalog(value);
      })
      .catch((failure) => {
        if (active) setCatalogError((failure as Error).message);
      });
    return () => {
      active = false;
    };
  }, [open, graph, String(version), catalog]);
  const names = useMemo(
    () => new Map(vertices.map((value) => [value.elementId, value.title])),
    [vertices],
  );
  const selected = new Set(sources.map((value) => value.elementId));
  const available = Object.keys(catalog?.schema.edges ?? {});
  const shown = vertices.filter((value) =>
    `${value.title} ${value.elementId}`
      .toLocaleLowerCase()
      .includes(search.toLocaleLowerCase()),
  );

  async function run() {
    if (busy || !catalog) return;
    setBusy(true);
    setError("");
    setCompleted(null);
    setInspected(null);
    setPage(0);
    try {
      const options = reachabilityOptions(
        version,
        sources,
        direction,
        types,
        hops,
        available,
      );
      const startedAt = new Date().toISOString();
      const result = await execution.run(
        "reachability",
        `/graphs/${encodeURIComponent(graph)}/query`,
        {
          cypher: reachabilityCypher,
          parameters: { options },
        },
      );
      if (!alive.current) return;
      assertReachabilityResult(result, options);
      setCompleted({
        result,
        request: options,
        source: executionSource(
          graph,
          reachabilityCypher,
          { options },
          undefined,
          startedAt,
          new Date().toISOString(),
          { type: "REACHABILITY" },
        ),
      });
    } catch (failure) {
      if (alive.current)
        setError(
          failure instanceof ApiError && failure.code === "VERSION_CONFLICT"
            ? "映射版本已变化，请重新执行原查询后再选择起点"
            : (failure as Error).message,
        );
    } finally {
      if (alive.current) setBusy(false);
    }
  }
  const rows =
    completed?.result.rows.slice(page * PAGE_SIZE, (page + 1) * PAGE_SIZE) ??
    [];
  return (
    <WorkspaceDrawer open={open} title="多起点影响范围" onClose={onClose}>
      <p className="subtle">
        从所选起点查询可达节点，返回最近距离和一个稳定来源 · 映射版本{" "}
        {String(version)}
      </p>
      <fieldset disabled={busy}>
        <legend>选择起点（{sources.length}）</legend>
        <label>
          查找画布节点
          <input
            aria-label="查找影响起点"
            value={search}
            onChange={(event) => setSearch(event.target.value)}
          />
        </label>
        <div
          className="reachability-sources"
          role="group"
          aria-label="影响范围起点列表"
        >
          {shown.map((vertex) => (
            <label key={vertex.elementId}>
              <input
                type="checkbox"
                aria-label={`选择起点 ${vertex.title}`}
                checked={selected.has(vertex.elementId)}
                onChange={() =>
                  onSources(toggleReachabilitySource(sources, vertex.elementId))
                }
              />
              <span>
                {vertex.title}
                <small>{vertex.elementId}</small>
              </span>
            </label>
          ))}
          {!shown.length && <p className="empty">没有匹配的画布节点</p>}
        </div>
        {!!sources.length && (
          <button type="button" onClick={() => onSources([])}>
            清空起点
          </button>
        )}
        <details>
          <summary>起点标签约束（可选）</summary>
          {sources.map((source) => {
            const vertex = vertices.find(
              (value) => value.elementId === source.elementId,
            );
            return (
              <label key={source.elementId}>
                {vertex?.title ?? source.elementId}
                <select
                  aria-label={`起点标签 ${vertex?.title ?? source.elementId}`}
                  value={source.label ?? ""}
                  onChange={(event) =>
                    onSources(
                      sources.map((value) =>
                        value.elementId !== source.elementId
                          ? value
                          : event.target.value
                            ? {
                                elementId: value.elementId,
                                label: event.target.value,
                              }
                            : { elementId: value.elementId },
                      ),
                    )
                  }
                >
                  <option value="">主身份，不限制子标签</option>
                  {(vertex?.labels ?? []).map((label) => (
                    <option key={label} value={label}>
                      {label}
                    </option>
                  ))}
                </select>
              </label>
            );
          })}
        </details>
        <div className="reachability-options">
          <label>
            方向
            <select
              aria-label="影响范围方向"
              value={direction}
              onChange={(event) => setDirection(event.target.value)}
            >
              <option value="OUT">出向</option>
              <option value="IN">入向</option>
              <option value="BOTH">双向</option>
            </select>
          </label>
          <label>
            最大跳数
            <input
              aria-label="影响范围最大跳数"
              inputMode="numeric"
              value={hops}
              onChange={(event) => setHops(event.target.value)}
            />
          </label>
        </div>
        <fieldset>
          <legend>关系类型（不选表示全部）</legend>
          <div className="reachability-types">
            {available.map((type) => (
              <label key={type}>
                <input
                  type="checkbox"
                  aria-label={`影响关系 ${type}`}
                  checked={types.includes(type)}
                  onChange={(event) =>
                    setTypes(
                      event.target.checked
                        ? [...types, type]
                        : types.filter((value) => value !== type),
                    )
                  }
                />
                {type}
              </label>
            ))}
          </div>
          {!catalog && !catalogError && (
            <p role="status">正在读取本版本关系类型</p>
          )}
          {catalogError && (
            <p className="error" role="alert">
              关系类型读取失败：{catalogError}，请关闭后重新打开
            </p>
          )}
        </fieldset>
        <p className="subtle">
          零跳包含起点自身；数量和执行预算按服务端配置校验，超限整条失败
        </p>
        <button
          className="primary"
          disabled={!sources.length || !catalog}
          onClick={() => void run()}
        >
          {busy ? "正在分析影响范围" : "分析影响范围"}
        </button>
      </fieldset>
      {error && (
        <p className="error" role="alert">
          {error}
        </p>
      )}
      <ExecutionControl
        value={execution.views.reachability}
        onStop={() => void execution.stop("reachability")}
        onRefresh={() => void execution.refresh("reachability")}
        onAbandon={() => execution.abandon("reachability")}
      />
      {completed && (
        <section aria-label="影响范围结果">
          <h3>可达节点 {completed.result.rows.length} 个</h3>
          <p className="subtle">
            本次结果包含起点，仅返回身份与距离；来源列不表示节点间存在直接关系
          </p>
          <ResultExport result={completed.result} source={completed.source} />
          {onQuery && (
            <button
              disabled={busy}
              onClick={() => {
                onClose();
                onQuery(reachabilityCypher, completed.source.parameters);
              }}
            >
              打开为可保存查询
            </button>
          )}
          <div className="table-scroll">
            <table>
              <thead>
                <tr>
                  <th>节点</th>
                  <th>最少跳数</th>
                  <th>最近起点</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((row) => (
                  <tr key={String(row[0])}>
                    <td title={String(row[0])}>
                      {names.get(String(row[0])) ?? String(row[0])}
                    </td>
                    <td>{String(row[1])}</td>
                    <td title={String(row[2])}>
                      {names.get(String(row[2])) ?? String(row[2])}
                    </td>
                    <td>
                      <button onClick={() => setInspected(String(row[0]))}>
                        查看节点属性
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <div className="actions" aria-label="影响范围结果分页">
            <button
              disabled={!page}
              onClick={() => setPage((value) => value - 1)}
            >
              上一页
            </button>
            <span>
              第 {page + 1} /{" "}
              {Math.max(1, Math.ceil(completed.result.rows.length / PAGE_SIZE))}{" "}
              页 · 每页 {PAGE_SIZE} 个节点
            </span>
            <button
              disabled={(page + 1) * PAGE_SIZE >= completed.result.rows.length}
              onClick={() => setPage((value) => value + 1)}
            >
              下一页
            </button>
          </div>
          <details>
            <summary>本次执行参数</summary>
            <pre className="json-view">{pretty(completed.request)}</pre>
          </details>
          {inspected && (
            <VertexInspector
              key={inspected}
              graph={graph}
              version={completed.result.version}
              vertex={{ elementId: inspected }}
            />
          )}
        </section>
      )}
    </WorkspaceDrawer>
  );
}
