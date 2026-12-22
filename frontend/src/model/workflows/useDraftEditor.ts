import { useEffect, useRef, useState } from "react";
import { api, ApiError, pretty, resource } from "../client";
import { emptyDraft } from "../types";
import type { Draft, Document, Published, Version } from "../types";
import { initialHistory, edit } from "../history.mjs";

export type ModelSelection = {
  kind: "vertices" | "edges";
  label: string;
} | null;

/** 草稿会话负责编辑历史、JSON缓冲和CAS保存，不把发布版本当作草稿修订。 */
export function useDraftEditor(graph: string, onSaved: () => void) {
  const [history, setHistory] = useState(() => initialHistory(emptyDraft()));
  const value = history.present;
  const [revision, setRevision] = useState<Version>(0);
  const [saved, setSaved] = useState(pretty(value));
  const [busy, setBusy] = useState(false),
    [ready, setReady] = useState(false);
  const [message, setMessage] = useState(""),
    [failure, setFailure] = useState("");
  const [selected, setSelected] = useState<ModelSelection>(null);
  const [jsonText, setJsonText] = useState(""),
    [mode, setMode] = useState<"form" | "json">("form");
  // generation绑定图切换与异步读取，旧图响应不能覆盖当前编辑器。
  const generation = useRef(0);
  const dirty =
    pretty(value) !== saved || (mode === "json" && jsonText !== pretty(value));
  function update(next: Draft) {
    setHistory((h) => edit(h, next));
    setMessage("");
  }
  /** 读取草稿，缺失时以当前发布映射建立初始编辑模型。 */
  async function load() {
    const token = ++generation.current;
    setReady(false);
    setBusy(true);
    setFailure("");
    setMessage("");
    try {
      let document: Document<Draft>;
      try {
        document = await api(resource(graph, "draft"));
      } catch (e) {
        if (!(e instanceof ApiError) || e.status !== 404) throw e;
        let draft = emptyDraft();
        try {
          const published = await api<Published>(`/graphs/${graph}/schema`);
          draft = {
            ...draft,
            baseVersion: published.version,
            schema: published.schema,
          };
        } catch (error) {
          if (!(error instanceof ApiError) || error.status !== 404) throw error;
        }
        document = { revision: 0, content: draft };
      }
      let currentVersion: Version | undefined;
      if (String(document.revision) !== "0") {
        try {
          currentVersion = (await api<Published>(`/graphs/${graph}/schema`))
            .version;
        } catch (e) {
          if (!(e instanceof ApiError) || e.status !== 404) throw e;
        }
      }
      if (token !== generation.current) return;
      if (
        currentVersion != null &&
        String(currentVersion) !== String(document.content.baseVersion)
      )
        setMessage(
          `映射版本已变化：当前 version ${currentVersion}，草稿基准 version ${document.content.baseVersion}；本地草稿保留，发布仍检查原基准版本`,
        );
      setHistory(initialHistory(document.content));
      setRevision(document.revision);
      setSaved(pretty(document.content));
      setJsonText(pretty(document.content));
      setSelected(null);
      setReady(true);
    } catch (e) {
      if (token === generation.current) setFailure((e as Error).message);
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
  /** CAS保存当前草稿；冲突只返回给用户，不覆盖本地未保存内容。 */
  async function save(snapshot = value) {
    let document: Document<Draft>;
    try {
      document = await api<Document<Draft>>(resource(graph, "draft"), {
        expectedRevision: revision,
        content: snapshot,
      });
    } catch (e) {
      if (e instanceof ApiError && e.code === "VERSION_CONFLICT")
        throw new ApiError(
          e.status,
          e.code,
          `${e.message}。可在“并发编辑与草稿副本”中读取差异并合并，或另存本地副本`,
        );
      throw e;
    }
    setRevision(document.revision);
    setHistory((h) => ({ ...h, present: document.content }));
    setSaved(pretty(document.content));
    setJsonText(pretty(document.content));
    onSaved();
    return document;
  }
  async function reviewDraft(
    work: (document: Document<Draft>) => Promise<void>,
  ) {
    setBusy(true);
    setFailure("");
    try {
      const document =
        !dirty && String(revision) !== "0"
          ? { revision, content: value }
          : await save();
      await work(document);
    } finally {
      setBusy(false);
    }
  }

  return {
    history,
    setHistory,
    value,
    revision,
    setRevision,
    saved,
    setSaved,
    busy,
    setBusy,
    ready,
    message,
    setMessage,
    failure,
    setFailure,
    selected,
    setSelected,
    jsonText,
    setJsonText,
    mode,
    setMode,
    dirty,
    update,
    load,
    save,
    reviewDraft,
  };
}
