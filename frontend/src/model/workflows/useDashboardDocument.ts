import { usePagedList } from "../usePagedList";
import { useEffect, useRef, useState } from "react";
import { api, ApiError, pretty, resource } from "../client";
import type { BoardSummary, Dashboard, Document, Version } from "../types";

type Options = {
  onReset: () => void;
  onLoaded: (document: Document<Dashboard>) => void;
};

/** 看板文档与结果分离；保存继续使用原revision，冲突时保留本地布局。 */
export function useDashboardDocument(
  graph: string,
  { onReset, onLoaded }: Options,
) {
  const [board, setBoard] = useState<Dashboard>({
    title: "图数据概览",
    cards: [],
  });
  const [revision, setRevision] = useState<Version>(0),
    [saved, setSaved] = useState("");
  const [busy, setBusy] = useState(false),
    [loaded, setLoaded] = useState(false);
  const [error, setError] = useState(""),
    [notice, setNotice] = useState("");
  const [boardId, setBoardId] = useState("default");
  // 迟到的旧看板响应不能触发新图的onLoaded或重置当前布局。
  const generation = useRef(0);
  const dirty = loaded && pretty(board) !== saved;
  const boardResource = (id = boardId) =>
    resource(graph, id === "default" ? "dashboard" : `dashboards/${id}`);
  /** 列表只加载摘要，正文在用户打开具体看板时读取。 */
  const {
    items: boards,
    nextAfter: after,
    loading: listBusy,
    list,
  } = usePagedList<BoardSummary>(
    graph,
    (cursor) =>
      api(
        resource(
          graph,
          `dashboards?limit=20${cursor ? "&after=" + encodeURIComponent(cursor) : ""}`,
        ),
      ),
    (item) => item.id,
  );
  useEffect(() => {
    void list().catch((e) => setError(e.message));
  }, [graph]);
  /** default是旧单看板路径的兼容别名。 */
  async function load(id = boardId) {
    const token = ++generation.current;
    setLoaded(false);
    setBusy(true);
    setError("");
    onReset();
    setBoardId(id);
    try {
      let document: Document<Dashboard>;
      try {
        document = await api(boardResource(id));
      } catch (e) {
        if (!(e instanceof ApiError) || e.status !== 404) throw e;
        document = {
          revision: 0,
          content: {
            title: id === "default" ? "图数据概览" : "新看板",
            cards: [],
          },
        };
      }
      if (token !== generation.current) return;
      document.content.cards = document.content.cards.map((c) => ({
        ...c,
        span: Number(c.span) as 6 | 12,
        height: Number(c.height),
      }));
      setBoard(document.content);
      setRevision(document.revision);
      setSaved(pretty(document.content));
      onLoaded(document);
      setLoaded(true);
    } catch (e) {
      if (token === generation.current) setError((e as Error).message);
    } finally {
      if (token === generation.current) setBusy(false);
    }
  }
  useEffect(() => {
    void load();
    return () => {
      generation.current++;
    };
  }, [graph]);
  /** 保存使用CAS revision；冲突保留本地布局。 */
  async function save() {
    setBusy(true);
    setError("");
    try {
      const document = await api<Document<Dashboard>>(boardResource(), {
        expectedRevision: revision,
        content: board,
      });
      setRevision(document.revision);
      setSaved(pretty(board));
      setNotice(`已保存 · revision ${document.revision}`);
      void list().catch((e) =>
        setError(`看板已保存，但列表回读失败：${e.message}`),
      );
    } catch (e) {
      setError((e as Error).message + "；本地卡片与布局已保留");
    } finally {
      setBusy(false);
    }
  }

  function accept(document: Document<Dashboard>) {
    const next = {
      ...document.content,
      cards: document.content.cards.map((card) => ({
        ...card,
        span: Number(card.span) as 6 | 12,
        height: Number(card.height),
      })),
    };
    setBoard(next);
    setSaved(pretty(next));
    setRevision(document.revision);
  }
  return {
    board,
    setBoard,
    revision,
    saved,
    busy,
    setBusy,
    loaded,
    error,
    setError,
    notice,
    setNotice,
    boardId,
    boards,
    after,
    listBusy,
    dirty,
    list,
    load,
    save,
    accept,
  };
}
