import { useEffect, useRef, useState } from "react";
import { api } from "../model/client";
import { useExecutions } from "../model/useExecutions";
import { executionSource } from "../model/result-export.mjs";
import {
  assertLocalAnalysisResult,
  localAnalysisOptions,
} from "../model/local-analysis.mjs";
import type { AnalysisVertex } from "../model/local-analysis.mjs";
import type {
  ExecutionSource,
  Published,
  Result,
  Version,
} from "../model/types";
import { ExecutionControl } from "./ExecutionControl";
import { Results } from "./Results";

/** 按需展开局部分析；选择范围显式列出，结果不自动加入原查询画布。 */
export function LocalAnalysisExplorer({
  graph,
  version,
  vertices,
  onQuery,
}: {
  graph: string;
  version: Version;
  vertices: AnalysisVertex[];
  onQuery?: (cypher: string, parameters: Record<string, unknown>) => void;
}) {
  const [open, setOpen] = useState(false);
  const [catalog, setCatalog] = useState<Published | null>(null);
  const [procedure, setProcedure] = useState<"jaccard" | "cycleDetection">(
    "jaccard",
  );
  const [left, setLeft] = useState(""),
    [right, setRight] = useState("");
  const [selected, setSelected] = useState<string[]>([]),
    [types, setTypes] = useState<string[]>([]);
  const [direction, setDirection] = useState("OUT");
  const [error, setError] = useState(""),
    [busy, setBusy] = useState(false);
  const [completed, setCompleted] = useState<{
    result: Result;
    source: ExecutionSource;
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
    if (!open || catalog) return;
    let active = true;
    void api<Published>(
      `/graphs/${encodeURIComponent(graph)}/schema/versions/${version}`,
    )
      .then((value) => {
        if (!active) return;
        if (String(value.version) !== String(version))
          throw new Error("画布映射版本不一致");
        setCatalog(value);
      })
      .catch((failure) => {
        if (active) setError((failure as Error).message);
      });
    return () => {
      active = false;
    };
  }, [open, graph, String(version), catalog]);
  const available = Object.keys(catalog?.schema.edges ?? {});
  function toggle(values: string[], value: string) {
    return values.includes(value)
      ? values.filter((item) => item !== value)
      : [...values, value];
  }
  async function run() {
    if (busy || !catalog) return;
    setBusy(true);
    setError("");
    setCompleted(null);
    try {
      const options = localAnalysisOptions(
        procedure,
        version,
        procedure === "jaccard" ? [left, right] : selected,
        types,
        direction,
        vertices,
        available,
      );
      const cypher = `CALL algo.${procedure}($options)`,
        parameters = { options };
      const started = new Date().toISOString();
      const result = await execution.run(
        "local-analysis",
        `/graphs/${encodeURIComponent(graph)}/query`,
        { cypher, parameters },
      );
      if (!alive.current) return;
      assertLocalAnalysisResult(result, procedure, version, options);
      setCompleted({
        result,
        source: executionSource(
          graph,
          cypher,
          parameters,
          undefined,
          started,
          new Date().toISOString(),
          { type: "LOCAL_ANALYSIS" },
        ),
      });
    } catch (failure) {
      if (alive.current) setError((failure as Error).message);
    } finally {
      if (alive.current) setBusy(false);
    }
  }
  return (
    <details
      className="panel"
      aria-label="局部关系分析"
      open={open}
      onToggle={(event) => setOpen(event.currentTarget.open)}
    >
      <summary>共同邻居 / Jaccard · 依赖判环</summary>
      {open && (
        <>
          <p className="subtle">
            只分析显式选择的范围。多条SQL的观察不代表Doris时点快照；不修改原查询或画布。
          </p>
          <fieldset disabled={busy}>
            <label>
              分析任务
              <select
                aria-label="局部分析任务"
                value={procedure}
                onChange={(event) =>
                  setProcedure(event.target.value as typeof procedure)
                }
              >
                <option value="jaccard">共同邻居 / Jaccard</option>
                <option value="cycleDetection">依赖判环 / 拓扑排序</option>
              </select>
            </label>
            {procedure === "jaccard" ? (
              <>
                <div className="actions">
                  {[
                    { title: "左端点", value: left, onChange: setLeft },
                    { title: "右端点", value: right, onChange: setRight },
                  ].map(({ title, value, onChange }) => (
                    <label key={title}>
                      {title}
                      <select
                        aria-label={title}
                        value={value}
                        onChange={(event) => onChange(event.target.value)}
                      >
                        <option value="">请选择节点</option>
                        {vertices.map((vertex) => (
                          <option
                            key={vertex.elementId}
                            value={vertex.elementId}
                          >
                            {vertex.title}
                          </option>
                        ))}
                      </select>
                    </label>
                  ))}
                </div>
                <label>
                  邻居方向
                  <select
                    aria-label="相似度方向"
                    value={direction}
                    onChange={(event) => setDirection(event.target.value)}
                  >
                    <option value="OUT">出边</option>
                    <option value="IN">入边</option>
                    <option value="BOTH">双向</option>
                  </select>
                </label>
                <p className="subtle">
                  平行边按邻居身份去重；空并集的Jaccard为null，不表示相似度为0。
                </p>
              </>
            ) : (
              <>
                <p>诱导顶点（已选{selected.length}个）</p>
                <div className="analysis-vertex-list">
                  {vertices.map((vertex) => (
                    <label key={vertex.elementId}>
                      <input
                        type="checkbox"
                        checked={selected.includes(vertex.elementId)}
                        onChange={() =>
                          setSelected((values) =>
                            toggle(values, vertex.elementId),
                          )
                        }
                      />
                      {vertex.title}
                    </label>
                  ))}
                </div>
                <p className="subtle">
                  只检查所选顶点之间的有向边，包括孤立点、自环。无环返回完整拓扑序；有环返回一条真实闭合证据路径，属性不回填。
                </p>
              </>
            )}
            <p>关系类型（必须选择）</p>
            <div className="actions">
              {available.map((type) => (
                <label key={type}>
                  <input
                    type="checkbox"
                    checked={types.includes(type)}
                    onChange={() => setTypes((values) => toggle(values, type))}
                  />
                  {type}
                </label>
              ))}
            </div>
            <button
              disabled={!catalog || !vertices.length}
              onClick={() => void run()}
            >
              执行局部分析
            </button>
          </fieldset>
          {error && (
            <p role="alert" className="error">
              {error}
            </p>
          )}
          <ExecutionControl
            value={execution.views["local-analysis"]}
            onStop={() => void execution.stop("local-analysis")}
            onRefresh={() => void execution.refresh("local-analysis")}
            onAbandon={() => execution.abandon("local-analysis")}
          />
          {completed && (
            <>
              {onQuery && (
                <button
                  onClick={() =>
                    onQuery(
                      completed.source.cypher,
                      completed.source.parameters,
                    )
                  }
                >
                  交给查询编辑器保存
                </button>
              )}
              <Results result={completed.result} source={completed.source} />
            </>
          )}
        </>
      )}
    </details>
  );
}
