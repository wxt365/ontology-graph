import { useEffect, useRef, useState } from "react";
import { ApiError, pretty, resource } from "../model/client";
import type { Version } from "../model/types";
import { useExecutions } from "../model/useExecutions";
import { ExecutionControl } from "./ExecutionControl";
import type { AddBatch } from "./ExplorationGraph";
import type { Result } from "../model/types";

/** 当前属性单独展示，不覆盖原查询结果或把两次读取包装成同一快照。 */
export function VertexInspector({
  graph,
  version,
  vertex,
  onBatch,
}: {
  graph: string;
  version: Version;
  vertex: { elementId: string; labels?: string[] };
  onBatch?: AddBatch;
}) {
  const [label, setLabel] = useState(vertex.labels?.[0] ?? "");
  const [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const [loaded, setLoaded] = useState<{ value: unknown; at: string } | null>(
    null,
  );
  const execution = useExecutions(graph);
  const alive = useRef(true);
  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
    };
  }, []);
  const [direction, setDirection] = useState("BOTH"),
    [types, setTypes] = useState(""),
    [limit, setLimit] = useState(20);
  const [page, setPage] = useState<{
    cursor: string | null;
    instanceId?: string;
    request: Record<string, unknown>;
    edges: string[];
    neighbors: string[];
  } | null>(null);
  async function load() {
    setBusy(true);
    setError("");
    setLoaded(null);
    try {
      const result = await execution.run(
        "vertex",
        resource(graph, "exploration/vertex"),
        {
          mappingVersion: version,
          elementId: vertex.elementId,
          ...(label ? { label } : {}),
        },
      );
      if (!alive.current) return;
      onBatch?.(result, "节点属性加载", {
        elementId: vertex.elementId,
        label: label || null,
      });
      setLoaded({ value: result.rows[0]?.[0], at: new Date().toISOString() });
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  async function expand(next = false) {
    const request =
      next && page
        ? { ...page.request, cursor: page.cursor }
        : {
            mappingVersion: version,
            elementId: vertex.elementId,
            ...(label ? { label } : {}),
            direction,
            relationshipTypes: types.trim()
              ? types.split(/[,，]/).map((value) => value.trim())
              : [],
            limit,
          };
    setBusy(true);
    setError("");
    if (!next) setPage(null);
    try {
      const value = await execution.run<{
        result: Result;
        nextCursor: string | null;
        edges: number;
        neighbors: number;
        instanceId?: string;
      }>(
        "vertex",
        resource(graph, "exploration/neighbors"),
        request,
        graph,
        next ? page?.instanceId : undefined,
      );
      if (!alive.current) return;
      onBatch?.(value.result, next ? "邻居续页" : "一跳邻居", request);
      const edgeIds = value.result.rows.map(
        (row) => (row[1] as { elementId: string }).elementId,
      );
      const neighborIds = value.result.rows.map(
        (row) => (row[2] as { elementId: string }).elementId,
      );
      setPage({
        cursor: value.nextCursor,
        instanceId: value.instanceId,
        request,
        edges: [...new Set([...(next && page ? page.edges : []), ...edgeIds])],
        neighbors: [
          ...new Set([...(next && page ? page.neighbors : []), ...neighborIds]),
        ],
      });
    } catch (e) {
      if (
        e instanceof ApiError &&
        [
          "CURSOR_RESTART_REQUIRED",
          "EXECUTION_OWNER_UNAVAILABLE",
          "EXECUTION_INSTANCE_CHANGED",
        ].includes(e.code)
      )
        setPage(null);
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <section className="vertex-inspector" aria-label="节点身份定位">
      <p className="subtle">
        按结果身份读取当前属性 · 映射版本 {String(version)}
        。原查询结果与导出保持原观察时间。
      </p>
      {error && (
        <p className="error" role="alert">
          {error}
        </p>
      )}
      <label>
        按标签定位（可选）
        <input
          aria-label="定位节点标签"
          disabled={busy}
          value={label}
          onChange={(e) => {
            setLabel(e.target.value);
            setPage(null);
            setLoaded(null);
          }}
        />
      </label>
      <button disabled={busy} onClick={() => void load()}>
        {busy ? "正在加载节点属性" : "加载当前节点属性"}
      </button>
      {onBatch && (
        <fieldset disabled={busy}>
          <legend>一跳邻居 · 按边分页</legend>
          <label>
            展开方向
            <select
              aria-label="邻居方向"
              value={direction}
              onChange={(e) => {
                setDirection(e.target.value);
                setPage(null);
              }}
            >
              <option value="OUT">出向</option>
              <option value="IN">入向</option>
              <option value="BOTH">双向</option>
            </select>
          </label>
          <label>
            关系类型（留空为全部，逗号分隔）
            <input
              aria-label="邻居关系类型"
              value={types}
              onChange={(e) => {
                setTypes(e.target.value);
                setPage(null);
              }}
            />
          </label>
          <label>
            每页边数
            <input
              aria-label="邻居每页边数"
              type="number"
              min={1}
              max={100}
              value={limit}
              onChange={(e) => {
                setLimit(Number(e.target.value));
                setPage(null);
              }}
            />
          </label>
          <button onClick={() => void expand()}>展开一跳邻居</button>
          {page && (
            <p className="subtle">
              本次展开已取得 {page.edges.length} 条边 · {page.neighbors.length}{" "}
              个去重邻居
            </p>
          )}
          {page?.cursor && (
            <button onClick={() => void expand(true)}>继续加载邻居</button>
          )}
          {page && !page.cursor && <p className="subtle">本次范围已无后续页</p>}
        </fieldset>
      )}
      <ExecutionControl
        value={execution.views.vertex}
        onStop={() => void execution.stop("vertex")}
        onRefresh={() => void execution.refresh("vertex")}
        onAbandon={() => execution.abandon("vertex")}
      />
      {loaded && (
        <div aria-label="节点当前属性">
          <p className="subtle">
            本次观察 {loaded.at} · 独立读取，不代表原结果快照
          </p>
          <pre>{pretty(loaded.value)}</pre>
        </div>
      )}
    </section>
  );
}
