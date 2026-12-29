import { useMemo, useRef, useState } from "react";
import {
  canvasBatches,
  appendBatch,
  batchSize,
} from "../model/exploration.mjs";
import { randomId } from "../model/ids.mjs";
import { pretty } from "../model/client";
import type {
  Result,
  Version,
  ExecutionSource,
  CanvasBatch,
  VersionModel,
} from "../model/types";
import { GraphCanvas } from "./GraphCanvas";
import { VertexInspector } from "./VertexInspector";
import { LocalAnalysisExplorer } from "./LocalAnalysisExplorer";
import { ReachabilityExplorer } from "./ReachabilityExplorer";
import { toggleReachabilitySource } from "../model/reachability.mjs";
import type { ReachabilitySource } from "../model/reachability.mjs";
import { PathExplorer, type PathEndpoint } from "./PathExplorer";

export type CanvasContext = {
  graph: string;
  version: Version;
  source?: ExecutionSource;
  onQuery?: (cypher: string, parameters: Record<string, unknown>) => void;
  display?: VersionModel["content"]["editor"];
};
export type { CanvasBatch } from "../model/types";
export type AddBatch = (
  result: Result,
  title: string,
  request: unknown,
) => void;
function batch(
  context: CanvasContext,
  rows: unknown[][],
  title: string,
  request?: unknown,
): CanvasBatch {
  return {
    id: randomId(),
    graph: context.graph,
    version: context.version,
    title,
    at: new Date().toISOString(),
    request,
    rows,
    bytes: batchSize(rows),
  };
}

export function ExplorationGraph({
  result,
  context,
  display,
}: {
  result: Pick<Result, "rows">;
  context: CanvasContext;
  display?: VersionModel["content"]["editor"];
}) {
  const initial = useMemo(
    () => ({
      ...batch(context, result.rows, "原查询结果", context.source),
      at: context.source?.receivedAt ?? new Date().toISOString(),
    }),
    [result, context.graph, String(context.version)],
  );
  return (
    <ExplorationCanvas
      key={initial.id}
      initial={initial}
      context={context}
      display={display}
    />
  );
}

function ExplorationCanvas({
  initial,
  context,
  display,
}: {
  initial: CanvasBatch;
  context: CanvasContext;
  display?: VersionModel["content"]["editor"];
}) {
  const [batches, setBatches] = useState([initial]),
    [hidden, setHidden] = useState<string[]>([]);
  const [start, setStart] = useState<PathEndpoint | null>(null),
    [finish, setFinish] = useState<PathEndpoint | null>(null);
  const [sources, setSources] = useState<ReachabilitySource[]>([]);
  const [selectingSources, setSelectingSources] = useState(false);
  const [impactOpen, setImpactOpen] = useState(false),
    [impactBusy, setImpactBusy] = useState(false);
  const epoch = useRef(0),
    current = useRef(batches);
  current.current = batches;
  const generation = epoch.current;
  const graph = useMemo(
    () => canvasBatches(batches, hidden, display),
    [batches, hidden, display],
  );
  const add: AddBatch = (result, title, request) => {
    if (generation !== epoch.current)
      throw new Error(
        "画布已清空或批次已移除，本次迟到结果未追加；请显式重新展开",
      );
    if (String(result.version) !== String(context.version))
      throw new Error("返回映射版本与画布不一致，请重新查询");
    const candidate = batch(context, result.rows, title, request);
    const next = appendBatch(current.current, candidate, display);
    current.current = next;
    setBatches(next);
  };
  function replace(next: CanvasBatch[], resetHidden = true) {
    epoch.current++;
    current.current = next;
    setBatches(next);
    if (resetHidden) setHidden([]);
    setStart(null);
    setFinish(null);
    setSources([]);
    setSelectingSources(false);
    setImpactOpen(false);
    setImpactBusy(false);
  }
  const vertices = graph.elements.flatMap((item) => {
    const value = item.data.value;
    if (
      item.data.source != null ||
      !value ||
      typeof value !== "object" ||
      !("elementId" in value) ||
      typeof value.elementId !== "string"
    )
      return [];
    const labels =
      "labels" in value && Array.isArray(value.labels)
        ? value.labels.filter(
            (label): label is string => typeof label === "string",
          )
        : [];
    return [
      {
        elementId: value.elementId,
        labels,
        title: item.data.label ?? value.elementId,
      },
    ];
  });
  return (
    <>
      <div className="subtle" aria-label="探索画布统计">
        画布 {graph.nodes} 个点 · {graph.edges} 条边 · {batches.length} 个批次 ·
        上限400点/800边
        {graph.omitted > 0 && (
          <strong> · 部分原始元素超过画布上限，请缩小查询范围</strong>
        )}
      </div>
      <p className="subtle">
        各批次独立读取，不代表同一数据快照；当前属性采用最后一批完整属性，原查询与导出保持原结果。
      </p>
      <div className="actions">
        <button onClick={() => replace([])}>清空画布</button>
        <button onClick={() => replace([initial])}>恢复原查询图</button>
        <button disabled={!hidden.length} onClick={() => setHidden([])}>
          显示隐藏元素（{hidden.length}）
        </button>
        <button
          disabled={impactBusy}
          aria-pressed={selectingSources}
          onClick={() => setSelectingSources((value) => !value)}
        >
          {selectingSources ? "完成起点选择" : "选择影响起点"}
        </button>
        <button
          onClick={() => {
            setSelectingSources(false);
            setImpactOpen(true);
          }}
        >
          多起点影响范围（{sources.length}）{impactBusy ? " · 执行中" : ""}
        </button>
      </div>
      {selectingSources && (
        <p role="status">
          点击画布节点加入或移出起点，绿色外圈表示已选；选完后打开多起点影响范围
        </p>
      )}
      <GraphCanvas
        elements={graph.elements}
        manageCanvas
        sourceSelection={{
          active: selectingSources && !impactBusy,
          ids: sources.map((source) => source.elementId),
          onToggle: (id) => {
            if (!impactBusy)
              setSources((values) => toggleReachabilitySource(values, id));
          },
        }}
        renderDetails={(value) => {
          const element = value as {
            elementId?: string;
            type?: string;
            labels?: string[];
          };
          if (typeof element.elementId !== "string") return null;
          const key =
            (element.type === "edge" ? "e:" : "v:") + element.elementId;
          const provenance = graph.elements.find(
            (item: { data: { id: string } }) => item.data.id === key,
          )?.data.provenance;
          return (
            <>
              <section aria-label="元素批次来源">
                <p className="subtle">来源批次：</p>
                {provenance?.batches.map((id: string) => {
                  const source = batches.find((batch) => batch.id === id);
                  return (
                    <p className="subtle" key={id}>
                      {source?.title} · {source?.at}
                      {provenance.propertyBatch === id ? " · 当前属性" : ""}
                    </p>
                  );
                })}
              </section>
              <button
                onClick={() =>
                  setHidden((items) => [...new Set([...items, key])])
                }
              >
                隐藏选中元素
              </button>
              {element.type !== "edge" && (
                <div className="actions">
                  <button
                    disabled={impactBusy}
                    onClick={() =>
                      setSources((values) =>
                        toggleReachabilitySource(values, element.elementId!),
                      )
                    }
                  >
                    {sources.some(
                      (source) => source.elementId === element.elementId,
                    )
                      ? "移出影响起点"
                      : "加入影响起点"}
                  </button>
                  <button
                    onClick={() =>
                      setStart({
                        elementId: element.elementId!,
                        label: element.labels?.[0] ?? "",
                      })
                    }
                  >
                    设为路径起点
                  </button>
                  <button
                    onClick={() =>
                      setFinish({
                        elementId: element.elementId!,
                        label: element.labels?.[0] ?? "",
                      })
                    }
                  >
                    设为路径终点
                  </button>
                </div>
              )}
              {element.type !== "edge" && (
                <VertexInspector
                  key={`${context.graph}/${String(context.version)}/${element.elementId}`}
                  graph={context.graph}
                  version={context.version}
                  vertex={{
                    elementId: element.elementId,
                    labels: element.labels,
                  }}
                  onBatch={add}
                />
              )}
            </>
          );
        }}
      />
      <PathExplorer
        key={epoch.current}
        graph={context.graph}
        version={context.version}
        vertices={graph.elements
          .filter(
            (item: { data: { source?: string } }) => item.data.source == null,
          )
          .flatMap((item) => {
            const value = item.data.value;
            if (
              !value ||
              typeof value !== "object" ||
              !("elementId" in value) ||
              typeof value.elementId !== "string"
            )
              return [];
            const labels =
              "labels" in value && Array.isArray(value.labels)
                ? value.labels
                : [];
            return [
              {
                elementId: value.elementId,
                label: typeof labels[0] === "string" ? labels[0] : "",
                title: item.data.label ?? "",
              },
            ];
          })}
        start={start}
        finish={finish}
        onStart={setStart}
        onFinish={setFinish}
        onQuery={context.onQuery}
        onBatch={add}
      />
      <LocalAnalysisExplorer
        key={`analysis-${epoch.current}`}
        graph={context.graph}
        version={context.version}
        vertices={vertices}
        onQuery={context.onQuery}
      />
      <ReachabilityExplorer
        key={`reachability-${epoch.current}`}
        graph={context.graph}
        version={context.version}
        vertices={vertices}
        sources={sources}
        open={impactOpen}
        onClose={() => setImpactOpen(false)}
        onSources={setSources}
        onBusy={setImpactBusy}
        onQuery={context.onQuery}
      />
      <details className="panel" aria-label="画布批次">
        <summary>画布批次与来源（{batches.length}）</summary>
        {batches.map((item) => (
          <div key={item.id} className="canvas-batch">
            <strong>{item.title}</strong>
            <p className="subtle">
              {item.at} · {item.id} · version {String(item.version)}
            </p>
            <button
              onClick={() =>
                replace(
                  current.current.filter((batch) => batch.id !== item.id),
                  false,
                )
              }
            >
              移除此批次
            </button>
            <details>
              <summary>请求和原始批次结果</summary>
              <pre className="json-view">
                {pretty({
                  graph: item.graph,
                  version: item.version,
                  observedAt: item.at,
                  request: item.request,
                  rows: item.rows,
                })}
              </pre>
            </details>
          </div>
        ))}
      </details>
    </>
  );
}
