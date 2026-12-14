import { useEffect, useRef, useState } from "react";
import { pretty, resource } from "../model/client";
import { useExecutions } from "../model/useExecutions";
import type { Result, Version } from "../model/types";
import type { AddBatch } from "./ExplorationGraph";
import { ExecutionControl } from "./ExecutionControl";

export type PathEndpoint = { elementId: string; label: string };
export type PathVertex = { elementId: string; label: string; title: string };
/** 起终点保留服务端完整身份；同长路径任选一条，顺序详情不按去重画布反推。 */
export function PathExplorer({
  graph,
  version,
  vertices,
  start,
  finish,
  onStart,
  onFinish,
  onBatch,
}: {
  graph: string;
  version: Version;
  vertices: PathVertex[];
  start: PathEndpoint | null;
  finish: PathEndpoint | null;
  onStart: (value: PathEndpoint | null) => void;
  onFinish: (value: PathEndpoint | null) => void;
  onBatch: AddBatch;
}) {
  const [direction, setDirection] = useState("BOTH"),
    [types, setTypes] = useState(""),
    [hops, setHops] = useState("5");
  const [busy, setBusy] = useState(false),
    [error, setError] = useState(""),
    [completed, setCompleted] = useState<{
      result: Result;
      request: unknown;
    } | null>(null);
  const execution = useExecutions(graph),
    alive = useRef(true);
  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
    };
  }, []);
  function endpoint(id: string) {
    const value = vertices.find((vertex) => vertex.elementId === id);
    return value ? { elementId: id, label: value.label } : null;
  }
  async function run() {
    if (!start || !finish || busy) return;
    setBusy(true);
    setError("");
    setCompleted(null);
    try {
      if (!/^(0|[1-9][0-9]{0,9})$/.test(hops) || Number(hops) > 2147483647)
        throw new Error(
          "最大跳数必须为0到2147483647的整数，搜索仍受服务端预算限制",
        );
      const request = {
        mappingVersion: version,
        start: {
          elementId: start.elementId,
          ...(start.label ? { label: start.label } : {}),
        },
        finish: {
          elementId: finish.elementId,
          ...(finish.label ? { label: finish.label } : {}),
        },
        direction,
        relationshipTypes: types.trim()
          ? types.split(/[,，]/).map((value) => value.trim())
          : [],
        maxHops: Number(hops),
      };
      const result = await execution.run(
        "path",
        resource(graph, "exploration/path"),
        request,
      );
      if (!alive.current) return;
      if (result.rows.length) onBatch(result, "两点最短路径", request);
      setCompleted({ result, request });
    } catch (e) {
      if (alive.current) setError((e as Error).message);
    } finally {
      if (alive.current) setBusy(false);
    }
  }
  return (
    <section className="panel" aria-label="两点最短路径">
      <h3>两点最短路径</h3>
      <p className="subtle">
        按跳数查询一条路径，边方向按真实源数据绘制；同长路径可任选一条。
      </p>
      <fieldset disabled={busy}>
        <div className="path-endpoints">
          <label>
            路径起点
            <select
              aria-label="路径起点"
              value={start?.elementId ?? ""}
              onChange={(e) => onStart(endpoint(e.target.value))}
            >
              <option value="">从画布选起点</option>
              {vertices.map((vertex) => (
                <option key={vertex.elementId} value={vertex.elementId}>
                  {vertex.title}
                </option>
              ))}
            </select>
          </label>
          <label>
            起点标签（可选）
            <input
              aria-label="路径起点标签"
              value={start?.label ?? ""}
              disabled={!start}
              onChange={(e) =>
                start && onStart({ ...start, label: e.target.value })
              }
            />
          </label>
          <label>
            路径终点
            <select
              aria-label="路径终点"
              value={finish?.elementId ?? ""}
              onChange={(e) => onFinish(endpoint(e.target.value))}
            >
              <option value="">从画布选终点</option>
              {vertices.map((vertex) => (
                <option key={vertex.elementId} value={vertex.elementId}>
                  {vertex.title}
                </option>
              ))}
            </select>
          </label>
          <label>
            终点标签（可选）
            <input
              aria-label="路径终点标签"
              value={finish?.label ?? ""}
              disabled={!finish}
              onChange={(e) =>
                finish && onFinish({ ...finish, label: e.target.value })
              }
            />
          </label>
        </div>
        <label>
          路径方向
          <select
            aria-label="路径方向"
            value={direction}
            onChange={(e) => setDirection(e.target.value)}
          >
            <option value="OUT">出向</option>
            <option value="IN">入向</option>
            <option value="BOTH">双向</option>
          </select>
        </label>
        <label>
          路径关系类型（留空为全部，最多32种）
          <input
            aria-label="路径关系类型"
            value={types}
            onChange={(e) => setTypes(e.target.value)}
          />
        </label>
        <label>
          最大跳数
          <input
            aria-label="路径最大跳数"
            type="number"
            min={0}
            max={2147483647}
            value={hops}
            onChange={(e) => setHops(e.target.value)}
          />
        </label>
        <button disabled={!start || !finish} onClick={() => void run()}>
          {busy ? "路径查询中" : "查询两点最短路径"}
        </button>
      </fieldset>
      {error && (
        <p className="error" role="alert">
          {error}
        </p>
      )}
      <ExecutionControl
        value={execution.views.path}
        onStop={() => void execution.stop("path")}
        onRefresh={() => void execution.refresh("path")}
        onAbandon={() => execution.abandon("path")}
      />
      {completed && (
        <div aria-label="两点路径结果">
          <p className="subtle">
            {completed.result.rows.length
              ? `已取得${String(completed.result.rows[0][1])}跳最短路径并追加独立批次`
              : "所选方向、关系类型和最大跳数内不可达，未追加批次"}{" "}
            · version {String(completed.result.version)}
          </p>
          <details>
            <summary>本次路径请求与顺序详情</summary>
            <pre className="json-view">{pretty(completed)}</pre>
          </details>
        </div>
      )}
    </section>
  );
}
