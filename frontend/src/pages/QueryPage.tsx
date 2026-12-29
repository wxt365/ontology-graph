import { lazy, Suspense, useEffect, useRef, useState } from "react";
import { Play, History } from "lucide-react";
import { api, query, pretty, parameters } from "../model/client";
import { executionSource } from "../model/result-export.mjs";
import type {
  Result,
  Version,
  ExecutionSource,
  VersionModel,
} from "../model/types";
import { Results } from "../components/Results";
import { QueryLibrary } from "../components/QueryLibrary";
import { useExecutions, type TrackedCall } from "../model/useExecutions";
import { ExecutionControl } from "../components/ExecutionControl";
import { WorkspaceDrawer } from "../components/WorkspaceDrawer";
const CypherEditor = lazy(() =>
  import("../components/CypherEditor").then((module) => ({
    default: module.CypherEditor,
  })),
);
export type QueryInput = {
  cypher: string;
  parameters: string;
  queryRef?: { id: string; revision: Version };
};
type Props = {
  graph: string;
  input: QueryInput;
  onChange: (input: QueryInput) => void;
  onCard: (input: QueryInput) => void;
  onDirty: (dirty: boolean) => void;
};
export function QueryPage({ graph, input, onChange, onCard, onDirty }: Props) {
  const [busy, setBusy] = useState(false),
    [error, setError] = useState(""),
    [result, setResult] = useState<Result | null>(null),
    [mapping, setMapping] = useState<VersionModel | null>(null);
  const [history, setHistory] = useState<
    (QueryInput & { time: string; graph: string; status: string })[]
  >([]);
  const generation = useRef(0);
  const [executed, setExecuted] = useState("");
  const [assetBusy, setAssetBusy] = useState(false);
  const [source, setSource] = useState<ExecutionSource | null>(null);
  const execution = useExecutions(graph);
  const [drawer, setDrawer] = useState<"library" | "history" | null>(null);
  const [assetAttention, setAssetAttention] = useState("");
  const [queryEdited, setQueryEdited] = useState(false);
  const [assetEdited, setAssetEdited] = useState(false);
  useEffect(() => {
    generation.current++;
    setBusy(false);
    setResult(null);
    setMapping(null);
    setSource(null);
    setError("");
    return () => {
      generation.current++;
    };
  }, [graph]);
  useEffect(() => {
    onDirty(queryEdited || assetEdited);
  }, [assetEdited, onDirty, queryEdited]);
  function setInput(next: QueryInput, edited = false) {
    onChange(next);
    if (edited) setQueryEdited(true);
  }
  async function run(
    work?: (execute: TrackedCall) => Promise<Result>,
    snapshot = { ...input },
  ) {
    const token = ++generation.current;
    setBusy(true);
    setError("");
    setResult(null);
    setMapping(null);
    setSource(null);
    const started = new Date().toLocaleTimeString();
    const startedAt = new Date().toISOString();
    try {
      const value = await (work
        ? work((path, body) => execution.run("query", path, body))
        : execution.run("query", `/graphs/${graph}/query`, {
            cypher: snapshot.cypher,
            parameters: parameters(snapshot.parameters),
          }));
      if (token !== generation.current) return;
      setResult(value);
      setSource(
        executionSource(
          graph,
          snapshot.cypher,
          parameters(snapshot.parameters),
          snapshot.queryRef,
          startedAt,
          new Date().toISOString(),
        ) as ExecutionSource,
      );
      setExecuted(pretty(snapshot));
      setHistory((h) =>
        [
          {
            ...snapshot,
            time: started,
            graph,
            status: `version ${value.version}`,
          },
          ...h,
        ].slice(0, 30),
      );
      try {
        const source = await api<VersionModel>(
          `/workbench/api/graphs/${graph}/versions/${value.version}/model`,
        );
        if (token === generation.current) setMapping(source);
      } catch (e) {
        if (token === generation.current)
          setError(`查询成功，但执行版本映射读取失败：${(e as Error).message}`);
      }
    } catch (e) {
      if (token === generation.current) {
        setError((e as Error).message);
        setHistory((h) =>
          [
            { ...snapshot, time: started, graph, status: "执行失败" },
            ...h,
          ].slice(0, 30),
        );
      }
    } finally {
      if (token === generation.current) setBusy(false);
    }
  }
  return (
    <div className="query-layout task-query">
      <div className="query-main">
        <section className="panel query-editor">
          <div className="panel-title">
            <h2>编写查询</h2>
            <span className="muted">只读 · 使用当前发布映射</span>
          </div>
          <div className="query-code-label">查询语句</div>
          <Suspense
            fallback={
              <p className="empty" role="status">
                正在加载查询编辑器
              </p>
            }
          >
            <CypherEditor
              graph={graph}
              parameterText={input.parameters}
              disabled={assetBusy}
              value={input.cypher}
              canExecute={!busy && !assetBusy && !!graph}
              onExecute={(cypher) => {
                const snapshot = {
                  cypher,
                  parameters: input.parameters,
                };
                setInput(snapshot);
                void run(undefined, snapshot);
              }}
              onChange={(cypher) =>
                setInput(
                  {
                    cypher,
                    parameters: input.parameters,
                  },
                  true,
                )
              }
            />
          </Suspense>
          <details
            className="query-parameters"
            open={
              input.parameters.trim() !== "{}" && input.parameters.trim() !== ""
                ? true
                : undefined
            }
          >
            <summary>
              查询参数
              {input.parameters.trim() !== "{}" &&
              input.parameters.trim() !== ""
                ? " · 已设置"
                : " · 可选"}
            </summary>
            <label>
              参数 JSON
              <textarea
                aria-label="查询参数"
                className="code parameters"
                disabled={assetBusy}
                value={input.parameters}
                onChange={(e) =>
                  setInput({ ...input, parameters: e.target.value }, true)
                }
                spellCheck={false}
              />
            </label>
          </details>
          <div className="actions">
            <button
              className="primary"
              disabled={busy || assetBusy || !graph}
              onClick={() => {
                const snapshot = {
                  cypher: input.cypher,
                  parameters: input.parameters,
                };
                setInput(snapshot);
                void run(undefined, snapshot);
              }}
            >
              <Play />
              {busy ? "执行中" : "执行查询"}
            </button>
            <button
              disabled={busy || assetBusy}
              onClick={() => setDrawer("library")}
            >
              打开查询库
            </button>
            <button onClick={() => setDrawer("history")}>
              最近执行{history.length ? ` · ${history.length}` : ""}
            </button>
            <button
              hidden={!result}
              disabled={
                !result || busy || assetBusy || executed !== pretty(input)
              }
              onClick={() => onCard(input)}
            >
              添加到看板
            </button>
          </div>
          {error && (
            <p role="alert" className="error">
              {error}
            </p>
          )}
        </section>
        <ExecutionControl
          value={execution.views.query}
          onStop={() => void execution.stop("query")}
          onRefresh={() => void execution.refresh("query")}
          onAbandon={() => execution.abandon("query")}
        />
        {assetAttention && (
          <p role="alert" className="error">
            {assetAttention}{" "}
            <button onClick={() => setDrawer("library")}>打开查询库处理</button>
          </p>
        )}
        {result ? (
          <Results
            result={result}
            mapping={mapping ?? undefined}
            source={source ?? undefined}
            onQuery={(cypher, values) => {
              if (
                busy ||
                assetBusy ||
                !window.confirm(
                  "将本次分析的实际执行参数载入查询编辑器？当前查询编辑将被替换，原结果仍保留。",
                )
              )
                return;
              setInput({ cypher, parameters: pretty(values) }, true);
              setDrawer("library");
            }}
          />
        ) : (
          <div className="panel empty">
            {busy
              ? "正在 Doris 上执行查询"
              : "执行查询后查看表格、实例子图和实际使用的映射版本"}
          </div>
        )}
      </div>
      <WorkspaceDrawer
        open={drawer === "library"}
        title="查询库与保存"
        onClose={() => setDrawer(null)}
      >
        <QueryLibrary
          graph={graph}
          input={input}
          disabled={busy}
          onChange={(next) => setInput(next)}
          onRun={(work, snapshot) => {
            setDrawer(null);
            return run(work, snapshot);
          }}
          onDirty={setAssetEdited}
          onBusy={setAssetBusy}
          onAttention={setAssetAttention}
        />
      </WorkspaceDrawer>
      <WorkspaceDrawer
        open={drawer === "history"}
        title="最近执行"
        onClose={() => setDrawer(null)}
      >
        <aside className="history">
          <h2>
            <History />
            本次会话
          </h2>
          <p className="subtle">最多保留 30 次执行，退出后清除</p>
          {history.map((item, i) => (
            <button
              className="history-item"
              key={i}
              onClick={() => {
                setInput(
                  {
                    cypher: item.cypher,
                    parameters: item.parameters,
                  },
                  true,
                );
                setDrawer(null);
              }}
            >
              <span>
                {item.time} · {item.graph} · {item.status}
              </span>
              <code>{item.cypher}</code>
            </button>
          ))}
          {!history.length && (
            <p className="empty">执行查询后可在这里重新载入语句与参数</p>
          )}
        </aside>
      </WorkspaceDrawer>
    </div>
  );
}
