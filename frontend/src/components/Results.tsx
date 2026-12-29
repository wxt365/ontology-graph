import { useMemo, useState } from "react";
import { isLosslessNumber } from "lossless-json";
import { instanceElements } from "../model/graph.mjs";
import { display, pretty } from "../model/client";
import type { Result, ExecutionSource, VersionModel } from "../model/types";
import { ResultExport } from "./ResultExport";
import { GraphCanvas } from "./GraphCanvas";
import { ExplorationGraph, type CanvasContext } from "./ExplorationGraph";
export function ResultTable({
  result,
}: {
  result: Pick<Result, "columns" | "rows">;
}) {
  return (
    <div className="table-scroll">
      <table>
        <thead>
          <tr>
            {result.columns.map((column, i) => (
              <th key={i}>{column}</th>
            ))}
          </tr>
        </thead>
        <tbody>
          {result.rows.map((row, i) => (
            <tr key={i}>
              {row.map((value, j) => (
                <td key={j}>
                  <pre>{display(value)}</pre>
                </td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
      {!result.rows.length && <p className="empty">无匹配结果</p>}
    </div>
  );
}
export function ResultGraph({
  result,
  context,
  display,
}: {
  result: Pick<Result, "rows">;
  context?: CanvasContext;
  display?: VersionModel["content"]["editor"];
}) {
  const graph = useMemo(
    () => instanceElements(result.rows, 400, 800, display),
    [result, display],
  );
  if (context)
    return (
      <ExplorationGraph result={result} context={context} display={display} />
    );
  return (
    <>
      <div className="subtle">
        画布 {graph.nodes} 个点 · {graph.edges} 条边 · 上限 400 点 / 800 边
        {graph.omitted > 0 && (
          <strong> · 部分元素超过画布上限，完整返回值请查看表格或 JSON</strong>
        )}
      </div>
      <GraphCanvas elements={graph.elements} />
    </>
  );
}
export function Results({
  result,
  mapping,
  source,
  onQuery,
}: {
  result: Result;
  mapping?: VersionModel;
  source?: ExecutionSource;
  onQuery?: (cypher: string, parameters: Record<string, unknown>) => void;
}) {
  const [view, setView] = useState("table");
  const [graphOpened, setGraphOpened] = useState(false);
  return (
    <div className="results">
      <div className="tabs">
        {[
          ["table", "表格"],
          ["graph", "实例图"],
          ["schema", "执行映射"],
          ["raw", "原始 JSON"],
        ].map(([id, title]) => (
          <button
            key={id}
            className={id === view ? "selected" : ""}
            onClick={() => {
              setView(id);
              if (id === "graph") setGraphOpened(true);
            }}
          >
            {title}
          </button>
        ))}
        <span className="version">
          version {String(result.version)} · {result.rows.length} 行
          {result.truncated ? " · 服务端已截断" : ""}
        </span>
        {source && <ResultExport result={result} source={source} />}
      </div>
      {view === "table" ? (
        <ResultTable result={result} />
      ) : view !== "graph" ? (
        <pre className="json-view">
          {pretty(
            view === "raw"
              ? result
              : mapping
                ? { version: mapping.version, schema: mapping.content.schema }
                : { message: "执行版本映射尚未读取" },
          )}
        </pre>
      ) : null}
      {graphOpened && (
        <div hidden={view !== "graph"}>
          <ResultGraph
            result={result}
            display={mapping?.content.editor}
            context={
              source
                ? {
                    graph: source.graph,
                    version: result.version,
                    source,
                    onQuery,
                  }
                : undefined
            }
          />
        </div>
      )}
    </div>
  );
}
export function Scalar({ result }: { result: Result }) {
  if (!result.rows.length) return <div className="scalar muted">无数据</div>;
  const value = result.rows[0][0];
  // LosslessNumber 本身也是对象；数值的 toString 通过 display 无损展示。
  const scalar =
    value == null || typeof value !== "object" || isLosslessNumber(value);
  if (result.rows.length !== 1 || result.columns.length !== 1 || !scalar)
    return (
      <p className="error">文本卡片要求单行单列标量，请调整查询或展示类型</p>
    );
  return <div className="scalar">{display(value)}</div>;
}
