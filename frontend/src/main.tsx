import { usePagedList } from "./model/usePagedList";
import { useCallback, useEffect, useState } from "react";
import { createRoot } from "react-dom/client";
import {
  Network,
  Terminal,
  PanelsTopLeft,
  LogOut,
  Plus,
  RefreshCw,
} from "lucide-react";
import { api, signIn, signOut } from "./model/client";
import type { GraphInfo, Card } from "./model/types";
import type { QueryInput } from "./pages/QueryPage";
import { DesignerPage } from "./pages/DesignerPage";
import { QueryPage } from "./pages/QueryPage";
import { AnalysisPage } from "./pages/AnalysisPage";
import { DashboardPage } from "./pages/DashboardPage";
import { GraphPicker } from "./components/GraphPicker";
import { PageSession } from "./components/PageSession";
import "./style.css";
function App() {
  const [bootstrap, setBootstrap] = useState<{
      requiresAuthentication: boolean;
    } | null>(null),
    [authenticated, setAuthenticated] = useState(false);
  const [username, setUsername] = useState(""),
    [password, setPassword] = useState(""),
    [error, setError] = useState(""),
    [busy, setBusy] = useState(false);
  const [graph, setGraph] = useState(""),
    [newGraph, setNewGraph] = useState("");
  const [page, setPage] = useState("model"),
    [dirty, setDirty] = useState({
      model: false,
      dashboard: false,
      query: false,
    }),
    [queryInputs, setQueryInputs] = useState<Record<string, QueryInput>>({}),
    [pending, setPending] = useState<QueryInput | null>(null);
  const modelDirty = useCallback(
      (value: boolean) => setDirty((d) => ({ ...d, model: value })),
      [],
    ),
    boardDirty = useCallback(
      (value: boolean) => setDirty((d) => ({ ...d, dashboard: value })),
      [],
    );
  const queryDirty = useCallback(
    (value: boolean) => setDirty((d) => ({ ...d, query: value })),
    [],
  );
  const { items: graphs, nextAfter: after, loading: listBusy, list, reset: resetGraphs } =
    usePagedList<GraphInfo>(
      "graphs",
      (cursor) => api(`/workbench/api/graphs?limit=100${cursor ? "&after=" + encodeURIComponent(cursor) : ""}`),
      (item) => item.graph,
    );
  async function initialize() {
    setError("");
    try {
      const result = await api<{ requiresAuthentication: boolean }>(
        "/workbench/api/bootstrap",
      );
      setBootstrap(result);
      if (!result.requiresAuthentication) {
        if (!(await list())) return;
        setAuthenticated(true);
      }
    } catch (e) {
      setError((e as Error).message);
    }
  }
  useEffect(() => {
    void initialize();
  }, []);
  useEffect(() => {
    const listener = (event: BeforeUnloadEvent) => {
      if (dirty.model || dirty.dashboard || dirty.query) {
        event.preventDefault();
        event.returnValue = "";
      }
    };
    window.addEventListener("beforeunload", listener);
    return () => window.removeEventListener("beforeunload", listener);
  }, [dirty]);
  async function login() {
    setBusy(true);
    setError("");
    try {
      signIn(username, password);
      if (!(await list())) return;
      setPassword("");
      setAuthenticated(true);
    } catch (e) {
      signOut();
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  function choose(name: string) {
    if (name === graph) return true;
    if (
      (dirty.model || dirty.dashboard || dirty.query) &&
      !window.confirm("当前图有未保存的草稿、查询或看板，放弃后切换？")
    )
      return false;
    setGraph(name);
    setDirty({ model: false, dashboard: false, query: false });
    setPending(null);
    return true;
  }
  function createGraph() {
    if (!/^[a-z][a-z0-9-]{0,63}$/.test(newGraph)) {
      setError(
        "图标识须小写字母开头，仅含小写字母、数字和连字符，最长 64 字符",
      );
      return;
    }
    if (!choose(newGraph)) return;
    setPage("model");
    setNewGraph("");
    setError("");
  }
  const current = queryInputs[graph] ?? {
    cypher: "MATCH (n) RETURN n LIMIT 25",
    parameters: "{}",
  };
  if (!authenticated)
    return (
      <div className="login">
        <div className="login-brand">
          <Network />
          <span>OntoGraph</span>
        </div>
        <h1>图工作台</h1>
        <p>设计点边映射，执行 Cypher，检查实际返回的数据</p>
        {bootstrap?.requiresAuthentication ? (
          <form
            onSubmit={(e) => {
              e.preventDefault();
              void login();
            }}
          >
            <label>
              服务账号
              <input
                autoComplete="username"
                required
                value={username}
                onChange={(e) => setUsername(e.target.value)}
              />
            </label>
            <label>
              密码
              <input
                type="password"
                autoComplete="current-password"
                required
                value={password}
                onChange={(e) => setPassword(e.target.value)}
              />
            </label>
            <button className="primary" disabled={busy}>
              {busy ? "正在连接" : "连接工作台"}
            </button>
            <p className="subtle">
              使用 HTTP 服务账号，凭据仅保留在本次页面内存中
            </p>
          </form>
        ) : (
          <button onClick={() => void initialize()}>重新连接</button>
        )}
        {error && (
          <p className="error" role="alert">
            {error}
          </p>
        )}
      </div>
    );
  return (
    <div className="app">
      <aside className="sidebar">
        <div className="brand">
          <Network />
          <div>
            OntoGraph<span>图工作台</span>
          </div>
        </div>
        <nav>
          {[
            ["model", "模型与映射", Network],
            ["query", "Cypher 查询", Terminal],
            ["dashboard", "数据看板", PanelsTopLeft],
            ["analysis", "图分析作业", Network],
          ].map(([id, title, Icon]) => {
            const Glyph = Icon as typeof Network;
            return (
              <button
                key={id as string}
                className={page === id ? "active" : ""}
                onClick={() => setPage(id as string)}
              >
                <Glyph />
                {title as string}
              </button>
            );
          })}
        </nav>
        <div className="graph-selector">
          <div className="panel-title">
            <h3>图空间</h3>
            <button
              aria-label="刷新图列表"
              disabled={listBusy}
              onClick={() => void list().catch((e) => setError(e.message))}
            >
              <RefreshCw />
            </button>
          </div>
          <GraphPicker
            value={graph}
            names={graphs.map((g) => g.graph)}
            onChange={choose}
          />
          {after && (
            <button
              disabled={listBusy}
              onClick={() => void list(after).catch((e) => setError(e.message))}
            >
              加载更多图
            </button>
          )}
          <div className="inline">
            <input
              aria-label="新图名称"
              value={newGraph}
              onChange={(e) => setNewGraph(e.target.value)}
              placeholder="新图标识"
            />
            <button aria-label="创建图空间" onClick={createGraph}>
              <Plus />
            </button>
          </div>
          <p className="subtle">新图保存草稿后加入列表</p>
        </div>
        <div className="sidebar-bottom">
          <span>Vertex · Edge · Property</span>
          {bootstrap?.requiresAuthentication && (
            <button
              onClick={() => {
                if (
                  (dirty.model || dirty.dashboard || dirty.query) &&
                  !window.confirm("放弃未保存编辑并退出？")
                )
                  return;
                signOut();
                setAuthenticated(false);
                resetGraphs();
                setGraph("");
                setQueryInputs({});
                setDirty({ model: false, dashboard: false, query: false });
              }}
            >
              <LogOut />
              退出连接
            </button>
          )}
        </div>
      </aside>
      <main>
        <header className="page-header">
          <div>
            <span className="eyebrow">{graph || "选择或创建一张图"}</span>
            <h1>
              {page === "model"
                ? "模型与映射"
                : page === "query"
                  ? "Cypher 查询"
                  : page === "analysis" ? "图分析作业" : "数据看板"}
            </h1>
          </div>
          <span className="header-note">只读图引擎</span>
        </header>
        {error && (
          <p className="error" role="alert">
            {error}
            <button onClick={() => setError("")}>关闭</button>
          </p>
        )}
        {graph ? (
          <div key={graph}>
            <PageSession active={page === "model"}>
              <DesignerPage
                graph={graph}
                onSaved={() => void list().catch((e) => setError(e.message))}
                onDirty={modelDirty}
              />
            </PageSession>
            <PageSession active={page === "query"}>
              <QueryPage
                onDirty={queryDirty}
                graph={graph}
                input={current}
                onChange={(value) =>
                  setQueryInputs((v) => ({ ...v, [graph]: value }))
                }
                onCard={(input) => {
                  setPending({ ...input });
                  setPage("dashboard");
                }}
              />
            </PageSession>
            <PageSession active={page === "analysis"}>
              <AnalysisPage graph={graph} />
            </PageSession>
            <PageSession active={page === "dashboard"}>
              <DashboardPage
                graph={graph}
                pending={pending}
                onConsumed={() => setPending(null)}
                onOpen={(card: Card) => {
                  if (
                    card.graph === graph &&
                    dirty.query &&
                    !window.confirm("放弃未保存查询编辑并打开卡片查询？")
                  )
                    return;
                  if (!choose(card.graph)) return;
                  setQueryInputs((v) => ({
                    ...v,
                    [card.graph]: {
                      cypher: card.cypher ?? "",
                      parameters: card.parameters,
                      ...(card.queryId
                        ? {
                            queryRef: {
                              id: card.queryId,
                              revision: card.queryRevision!,
                            },
                          }
                        : {}),
                    },
                  }));
                  setPage("query");
                }}
                onDirty={boardDirty}
              />
            </PageSession>
          </div>
        ) : (
          <section className="panel empty workspace-empty">
            <Network />
            <h2>从 Doris 表开始建立图映射</h2>
            <p>选择左侧已有图，或创建一张图，逐步配置顶点、边和属性</p>
            <form
              className="start-graph"
              onSubmit={(event) => {
                event.preventDefault();
                createGraph();
              }}
            >
              <label>
                图标识
                <input
                  aria-label="建图标识"
                  value={newGraph}
                  maxLength={64}
                  placeholder="例如 customer-orders"
                  onChange={(event) => setNewGraph(event.target.value)}
                />
              </label>
              <button className="primary" type="submit">
                开始建图
              </button>
            </form>
            <ol className="mapping-steps" aria-label="建图流程">
              <li>1 · 选择 Doris 表</li>
              <li>2 · 配置顶点和边</li>
              <li>3 · 检查并发布</li>
            </ol>
            <p className="subtle">
              使用服务已配置的 Doris 连接；创建图不会创建数据库或复制业务数据
            </p>
          </section>
        )}
      </main>
    </div>
  );
}
createRoot(document.getElementById("root")!).render(<App />);
