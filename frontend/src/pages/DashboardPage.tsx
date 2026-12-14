import { randomId } from "../model/ids.mjs";
import { useEffect, useState } from "react";
import { Save, RefreshCw, Plus, ArrowUp, ArrowDown } from "lucide-react";
import { api, pretty, resource } from "../model/client";
import type {
  Card,
  Dashboard,
  Document,
  Published,
} from "../model/types";
import type { QueryInput } from "./QueryPage";
import { ResultGraph, ResultTable, Scalar } from "../components/Results";
import { BoundCardPanel } from "../components/BoundCardPanel";
import { ResultExport } from "../components/ResultExport";
import { useDashboardDocument } from "../model/workflows/useDashboardDocument";
import { useCardRefreshQueue } from "../model/workflows/useCardRefreshQueue";
import { ExecutionControl } from "../components/ExecutionControl";

type Props = {
  graph: string;
  pending: QueryInput | null;
  onConsumed: () => void;
  onOpen: (card: Card) => void;
  onDirty: (dirty: boolean) => void;
};
const makeCard = (graph: string, input: QueryInput): Card => ({
  id: randomId(),
  title: "查询卡片",
  graph,
  cypher: input.queryRef ? null : input.cypher,
  parameters: input.parameters,
  ...(input.queryRef
    ? { queryId: input.queryRef.id, queryRevision: input.queryRef.revision }
    : {}),
  view: "table",
  span: 6,
  height: 320,
});
export function DashboardPage({
  graph,
  pending,
  onConsumed,
  onOpen,
  onDirty,
}: Props) {
  const [editing, setEditing] = useState<string | null>(null);
  const [configure, setConfigure] = useState(false);
  const [overrides, setOverrides] = useState<Record<string, string>>({});
  const document = useDashboardDocument(graph, {
    onReset: () => { refreshQueue.reset(); setOverrides({}); },
    onLoaded: (value) => {
      setEditing(null);
      setConfigure(String(value.revision) === "0" && value.content.cards.length === 0);
    },
  });
  const { board, setBoard, revision, saved, busy, setBusy, loaded, error, setError,
    notice, setNotice, boardId, boards, after, listBusy, dirty, list, load, save } = document;
  const refreshQueue = useCardRefreshQueue(graph, document, overrides);
  const { status, setStatus, running, refresh, executionControl } = refreshQueue;
  useEffect(() => { onDirty(dirty); }, [dirty, onDirty]);
  useEffect(() => {
    if (!pending || !loaded) return;
    if (board.cards.length >= 24) setError("最多 24 张卡片，请先移除卡片");
    else {
      const card = makeCard(graph, pending);
      setBoard((b) => ({ ...b, cards: [...b.cards, card] }));
      setEditing(card.id);
      setConfigure(true);
    }
    onConsumed();
  }, [pending, loaded]);
  function change(card: Card) {
    setBoard((b) => ({
      ...b,
      cards: b.cards.map((c) => (c.id === card.id ? card : c)),
    }));
    setStatus((s) => {
      const next = { ...s };
      delete next[card.id];
      return next;
    });
  }
  async function defaults() {
    if (
      board.cards.length &&
      !window.confirm("用默认概览替换当前卡片？保存后才会写入服务端。")
    )
      return;
    setBusy(true);
    setError("");
    try {
      const mapping = await api<Published>(`/graphs/${graph}/schema`);
      const card = (
        title: string,
        cypher: string,
        view: Card["view"] = "text",
      ) => ({
        ...makeCard(graph, { cypher, parameters: "{}" }),
        title,
        view,
        height: view === "graph" ? 400 : 160,
      });
      const cards = [
        card("顶点总数", "MATCH (n) RETURN count(DISTINCT n)"),
        card("边总数", "MATCH ()-[r]->() RETURN count(r)"),
      ];
      for (const label of Object.keys(mapping.schema.vertices).slice(0, 6))
        cards.push(card(label, `MATCH (n:${label}) RETURN count(DISTINCT n)`));
      const edge = Object.entries(mapping.schema.edges)[0];
      if (edge)
        cards.push(
          card(
            "关系样例",
            `MATCH p=(a:${edge[1].from})-[r:${edge[0]}]->(b:${edge[1].to}) RETURN p LIMIT 50`,
            "graph",
          ),
        );
      setBoard({ title: "图数据概览", cards });
      setStatus({});
      setNotice("默认概览已生成，手动刷新取得真实数据");
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  const versions = [
    ...new Set(
      Object.values(status).flatMap((s) =>
        s.result ? [String(s.result.version)] : [],
      ),
    ),
  ];
  function changedDocument(value: Document<Dashboard>, cardId: string) {
    document.accept(value);
    setStatus((s) => ({
      ...s,
      [cardId]: {
        ...s[cardId],
        review: undefined,
        error: s[cardId]?.result
          ? "卡片配置已更新，下方保留上次成功数据，请手动刷新"
          : undefined,
      },
    }));
    void list().catch((e) => setError(e.message));
  }
  return (
    <div
      className={`task-dashboard${configure ? " configuring" : ""}`}
      aria-busy={!loaded || busy}
    >
      <section className="board-selector">
        <label>
          选择看板
          <select
            aria-label="选择看板"
            value={boardId}
            disabled={busy || running}
            onChange={(e) => {
              if (!dirty || window.confirm("放弃当前未保存看板配置并切换？"))
                void load(e.target.value);
            }}
          >
            {!boards.some((item) => item.id === boardId) && (
              <option value={boardId}>{board.title}</option>
            )}
            {boards.map((item) => (
              <option key={item.id} value={item.id}>
                {item.title} ·{" "}
                {item.id === "default" ? "默认" : item.id.slice(0, 8)}
              </option>
            ))}
          </select>
        </label>
        <details
          className="board-more"
          onClick={(event) => {
            if ((event.target as Element).closest("button"))
              event.currentTarget.open = false;
          }}
          onBlur={(event) => {
            if (
              !event.currentTarget.contains(event.relatedTarget as Node | null)
            )
              event.currentTarget.open = false;
          }}
        >
          <summary>更多看板操作</summary>
          <div className="actions">
            <button
              disabled={busy || running}
              onClick={() => {
                if (
                  pretty(board) === saved ||
                  window.confirm("放弃未保存卡片和布局并重读？")
                )
                  void load();
              }}
            >
              重读
            </button>
            <button
              disabled={busy || running}
              onClick={() => {
                if (!dirty || window.confirm("放弃当前未保存配置并新建看板？"))
                  void load(randomId());
              }}
            >
              新建看板
            </button>
            <button
              disabled={busy || running || listBusy}
              onClick={() => void list().catch((e) => setError(e.message))}
            >
              刷新看板列表
            </button>
            {after && (
              <button
                disabled={busy || running || listBusy}
                onClick={() =>
                  void list(after).catch((e) => setError(e.message))
                }
              >
                更多看板
              </button>
            )}
          </div>
        </details>
      </section>
      <div className="toolbar board-toolbar">
        <div>
          <h2>{board.title}</h2>
          <span className="version">
            {board.cards.length} 张卡片 · 手动刷新{dirty ? " · 配置未保存" : ""}
          </span>
        </div>
        <div className="actions">
          <button
            disabled={busy || running || !loaded}
            onClick={() => {
              setConfigure(!configure);
              setEditing(null);
            }}
          >
            {configure ? "完成编辑" : "编辑看板"}
          </button>
          <div className="actions board-config-actions" hidden={!configure}>
            <button
              disabled={busy || running || !loaded}
              onClick={() => void defaults()}
            >
              生成默认概览
            </button>
            <button
              disabled={busy || running || !loaded || board.cards.length >= 24}
              onClick={() => {
                const card = makeCard(graph, {
                  cypher: "MATCH (n) RETURN n LIMIT 25",
                  parameters: "{}",
                });
                setBoard((b) => ({ ...b, cards: [...b.cards, card] }));
                setEditing(card.id);
              }}
            >
              <Plus />
              添加卡片
            </button>
            <button
              disabled={busy || running || !loaded}
              onClick={() => void save()}
            >
              <Save />
              保存布局
            </button>
          </div>
          <button
            className="primary"
            disabled={busy || running || !loaded}
            onClick={() => void refresh()}
          >
            <RefreshCw />
            {running ? "刷新中" : "刷新看板"}
          </button>
          {running && (
            <button
              onClick={refreshQueue.stop}
            >
              停止本次刷新
            </button>
          )}
        </div>
      </div>
      <details className="overview-definition">
        <summary>统计口径 · 标签分项可能重叠</summary>
        <p className="subtle" aria-label="默认概览统计口径">
          默认概览按图内唯一顶点身份统计总数，各标签按唯一成员分别统计，标签分项可能重叠。可从卡片打开相同查询核对统计口径。
        </p>
      </details>
      {error && (
        <p className="error" role="alert">
          {error}
        </p>
      )}
      {notice && <p className="notice">{notice}</p>}
      {versions.length > 1 && (
        <p className="error">
          本次结果使用了不同映射版本（{versions.join(" / ")}），请重新刷新核对
        </p>
      )}
      <label className="board-title" hidden={!configure}>
        看板名称
        <input
          value={board.title}
          disabled={!loaded || busy}
          onChange={(e) => setBoard({ ...board, title: e.target.value })}
        />
      </label>
      {dirty && !configure && (
        <p className="notice">
          看板配置尚未保存{" "}
          <button onClick={() => setConfigure(true)}>继续编辑并保存</button>
        </p>
      )}
      {!board.cards.length && (
        <div className="panel empty">
          添加查询卡片，或从当前发布映射生成真实数据概览
        </div>
      )}
      <div className="dashboard-grid">
        {board.cards.map((card, index) => {
          const execution = status[card.id] ?? {};
          return (
            <section
              className="panel dashboard-card"
              key={card.id}
              style={{
                gridColumn: `span ${card.span}`,
                minHeight: card.height,
              }}
            >
              <div className="panel-title">
                <h3>{card.title}</h3>
                <div className="actions">
                  <button
                    hidden={!configure}
                    disabled={running || busy}
                    onClick={() =>
                      setEditing(editing === card.id ? null : card.id)
                    }
                  >
                    编辑
                  </button>
                  <button
                    disabled={running || busy}
                    onClick={() => void refresh([card])}
                    aria-label={`刷新 ${card.title}`}
                  >
                    <RefreshCw />
                  </button>
                </div>
              </div>
              {execution.error && (
                <p className="error">
                  {execution.error}
                  {execution.result ? " · 下方保留上次成功数据" : ""}
                </p>
              )}
              {configure && editing === card.id ? (
                <fieldset disabled={busy || running}>
                  <label>
                    标题
                    <input
                      aria-label="卡片标题"
                      value={card.title}
                      onChange={(e) =>
                        change({ ...card, title: e.target.value })
                      }
                    />
                  </label>
                  <label>
                    查询
                    <textarea
                      className="code"
                      aria-label="卡片查询"
                      value={card.cypher ?? ""}
                      disabled={!!card.queryId}
                      onChange={(e) =>
                        change({ ...card, cypher: e.target.value })
                      }
                    />
                  </label>
                  {card.queryId && (
                    <p className="subtle">
                      绑定查询 {card.queryId} · revision{" "}
                      {String(card.queryRevision)}
                      ；修改正文请在查询页另存或生成新修订
                    </p>
                  )}
                  <label>
                    参数 JSON
                    <textarea
                      className="code"
                      aria-label="卡片参数"
                      value={card.parameters}
                      onChange={(e) =>
                        change({ ...card, parameters: e.target.value })
                      }
                    />
                  </label>
                  <div className="inline">
                    <label>
                      展示
                      <select
                        aria-label="卡片展示"
                        value={card.view}
                        onChange={(e) =>
                          change({
                            ...card,
                            view: e.target.value as Card["view"],
                          })
                        }
                      >
                        <option value="text">文本</option>
                        <option value="table">表格</option>
                        <option value="graph">实例图</option>
                      </select>
                    </label>
                    <label>
                      宽度
                      <select
                        aria-label="卡片宽度"
                        value={card.span}
                        onChange={(e) =>
                          change({
                            ...card,
                            span: Number(e.target.value) as 6 | 12,
                          })
                        }
                      >
                        <option value={6}>半行</option>
                        <option value={12}>整行</option>
                      </select>
                    </label>
                    <label>
                      高度
                      <input
                        type="number"
                        min={160}
                        max={800}
                        step={4}
                        value={card.height}
                        onChange={(e) =>
                          change({ ...card, height: Number(e.target.value) })
                        }
                      />
                    </label>
                  </div>
                  <div className="actions">
                    <button
                      disabled={index === 0}
                      onClick={() => {
                        const cards = [...board.cards];
                        [cards[index - 1], cards[index]] = [
                          cards[index],
                          cards[index - 1],
                        ];
                        setBoard({ ...board, cards });
                      }}
                      aria-label="向上移动"
                    >
                      <ArrowUp />
                    </button>
                    <button
                      disabled={index === board.cards.length - 1}
                      onClick={() => {
                        const cards = [...board.cards];
                        [cards[index + 1], cards[index]] = [
                          cards[index],
                          cards[index + 1],
                        ];
                        setBoard({ ...board, cards });
                      }}
                      aria-label="向下移动"
                    >
                      <ArrowDown />
                    </button>
                    <button onClick={() => onOpen(card)}>在查询页打开</button>
                    <button
                      className="danger"
                      onClick={() => {
                        if (window.confirm(`移除卡片 ${card.title}？`))
                          setBoard({
                            ...board,
                            cards: board.cards.filter((c) => c.id !== card.id),
                          });
                      }}
                    >
                      移除
                    </button>
                  </div>
                </fieldset>
              ) : (
                <>
                  {execution.busy && (
                    <p className="subtle">执行中 · {execution.started}</p>
                  )}
                  {execution.result ? (
                    <div className="card-result">
                      {card.view === "text" ? (
                        <Scalar result={execution.result} />
                      ) : card.view === "graph" ? (
                        <ResultGraph
                          result={execution.result}
                          context={
                            execution.source
                              ? {
                                  graph: execution.source.graph,
                                  version: execution.result.version,
                                  source: execution.source,
                                }
                              : undefined
                          }
                        />
                      ) : (
                        <ResultTable result={execution.result} />
                      )}
                    </div>
                  ) : (
                    !execution.busy && (
                      <p className="empty">点击刷新取得查询结果</p>
                    )
                  )}
                  {execution.result && (
                    <p className="subtle">
                      version {String(execution.result.version)} ·{" "}
                      {execution.completed}
                      {execution.sourceRevision != null
                        ? ` · 查询 revision ${execution.sourceRevision}`
                        : ""}
                      {execution.result.truncated ? " · 服务端已截断" : ""}
                    </p>
                  )}
                </>
              )}
              {execution.review && !execution.review.executable && (
                <p className="card-attention">
                  需要检查查询绑定，请打开“参数与更多”处理
                </p>
              )}
              <ExecutionControl
                value={executionControl.views[card.id]}
                onStop={() => void executionControl.stop(card.id)}
                onRefresh={() => void executionControl.refresh(card.id)}
                onAbandon={() => executionControl.abandon(card.id)}
              />
              <details className="card-tools">
                <summary>
                  参数与更多
                  {overrides[card.id] && overrides[card.id].trim() !== "{}"
                    ? " · 已设置参数"
                    : ""}
                </summary>
                <label className="runtime-parameters">
                  本次参数 JSON（覆盖保存值）
                  <textarea
                    aria-label={`本次参数 ${card.title}`}
                    className="code parameters"
                    disabled={busy || running}
                    value={overrides[card.id] ?? "{}"}
                    onChange={(e) =>
                      setOverrides((o) => ({ ...o, [card.id]: e.target.value }))
                    }
                  />
                </label>
                {execution.result && execution.source && (
                  <ResultExport
                    result={execution.result}
                    source={execution.source}
                  />
                )}
                {card.queryId && (
                  <p className="subtle">
                    固定查询 revision {String(card.queryRevision)}
                    {execution.review &&
                    String(execution.review.latestRevision) !==
                      String(card.queryRevision)
                      ? ` · 有新修订 ${execution.review.latestRevision}，需显式采用`
                      : ""}
                  </p>
                )}
                {card.queryId && (
                  <BoundCardPanel
                    graph={graph}
                    boardId={boardId}
                    boardRevision={revision}
                    card={card}
                    disabled={busy || running || dirty}
                    review={execution.review}
                    runtimeParameters={overrides[card.id] ?? "{}"}
                    onBusy={setBusy}
                    onDocument={(doc) => changedDocument(doc, card.id)}
                  />
                )}
              </details>
            </section>
          );
        })}
      </div>
    </div>
  );
}
