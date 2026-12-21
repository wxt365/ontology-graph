import { useEffect, useRef, useState } from "react";
import { api, ApiError, CONTROL_TIMEOUT_MS } from "../client";
import { randomId } from "../ids.mjs";
import {
  analysisTerminalStates,
  exportAnalysis,
  wccProjection,
} from "../analysis-jobs.mjs";
import type {
  AnalysisJobListing,
  AnalysisJobPage,
  AnalysisJobStatus,
  Published,
} from "../types";

type FileWriter = {
  write: (value: string) => Promise<void>;
  close: () => Promise<void>;
  abort: () => Promise<void>;
};
type SaveWindow = Window & {
  showSaveFilePicker?: (options: {
    suggestedName: string;
  }) => Promise<{ createWritable: () => Promise<FileWriter> }>;
};
/** 每个图空间独立管理作业的提交、恢复和轮询，旧请求不得覆盖后续操作。 */
export function useAnalysisJobs(graph: string) {
  const base = `/workbench/api/graphs/${encodeURIComponent(graph)}/analysis`;
  const [catalog, setCatalog] = useState<Published | null>(null);
  const [listing, setListing] = useState<AnalysisJobListing | null>(null);
  const [node, setNode] = useState("");
  const [vertices, setVertices] = useState<string[]>([]),
    [edges, setEdges] = useState<string[]>([]),
    [sourceVersion, setSourceVersion] = useState("");
  const [job, setJob] = useState<AnalysisJobStatus | null>(null),
    [page, setPage] = useState<AnalysisJobPage | null>(null);
  const [pendingId, setPendingId] = useState<string | null>(null),
    [recoverId, setRecoverId] = useState("");
  const [isolatedOnly, setIsolatedOnly] = useState(false);
  const [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const [exporting, setExporting] = useState(false),
    [exportRows, setExportRows] = useState(0);
  const [auto, setAuto] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const catalogGeneration = useRef(0);
  const listingGeneration = useRef(0);
  const generation = useRef(0),
    mounted = useRef(true),
    exportAbort = useRef<AbortController | null>(null);
  const path = (id: string, owner = node) =>
    `${base}/${encodeURIComponent(owner)}/${encodeURIComponent(id)}`;
  const selectedPath = job ? path(job.id, job.ownerNode) : null;
  async function refreshCatalog() {
    const token = ++catalogGeneration.current;
    setRefreshing(true);
    try {
      const value = await api<Published>(
        `/graphs/` + encodeURIComponent(graph) + "/schema",
      );
      if (!mounted.current || token !== catalogGeneration.current) return;
      if (catalog && String(catalog.version) !== String(value.version)) {
        setVertices([]);
        setEdges([]);
        setIsolatedOnly(false);
        setError("映射版本已变化，请按最新映射重新选择顶点及关系后提交");
      }
      setCatalog(value);
    } catch (failure) {
      if (mounted.current && token === catalogGeneration.current) {
        setCatalog(null);
        setVertices([]);
        setEdges([]);
        setIsolatedOnly(false);
        setError((failure as Error).message);
      }
    } finally {
      if (mounted.current && token === catalogGeneration.current)
        setRefreshing(false);
    }
  }

  function refresh() {
    void load();
    void refreshCatalog();
  }

  useEffect(() => {
    mounted.current = true;
    refresh();
    return () => {
      mounted.current = false;
      generation.current++;
      exportAbort.current?.abort();
    };
  }, [graph]);
  async function load(owner = node, after?: string) {
    const token = ++listingGeneration.current;
    try {
      const result = await api<AnalysisJobListing>(
        `${base}?limit=20${owner ? "&node=" + encodeURIComponent(owner) : ""}${after ? "&after=" + after : ""}`,
      );
      if (!mounted.current) return;
      if (token !== listingGeneration.current) return;
      if (
        (owner && owner !== result.ownerNode) ||
        result.items.some(
          (item) => item.graph !== graph || item.ownerNode !== result.ownerNode,
        )
      )
        throw new Error("列表响应归属不一致");
      setListing(result);
      setNode(result.ownerNode);
    } catch (failure) {
      if (mounted.current && token === listingGeneration.current)
        setError((failure as Error).message);
    }
  }
  async function observe(id: string, owner = node, polling = false) {
    if (
      busy ||
      exporting ||
      (pendingId && (pendingId !== id || owner !== node))
    )
      return;
    const token = ++generation.current;
    if (!polling) setAuto(false);
    try {
      const value = await api<AnalysisJobStatus>(
        path(id, owner),
        undefined,
        "GET",
        { timeoutMs: CONTROL_TIMEOUT_MS },
      );
      if (!mounted.current || token !== generation.current) return;
      if (value.id !== id || value.ownerNode !== owner || value.graph !== graph)
        throw new Error("作业响应归属不一致");
      setJob(value);
      if (id === pendingId) setPendingId(null);
      setRecoverId(id);
      setPage(null);
      setError("");
      if (!polling) setAuto(id !== job?.id || owner !== job?.ownerNode || auto);
    } catch (failure) {
      if (!mounted.current || token !== generation.current) return;
      setAuto(false);
      setError((failure as Error).message);
    }
  }

  useEffect(() => {
    if (!job || busy || !auto || analysisTerminalStates.has(job.state)) return;
    const token = generation.current;
    const timer = window.setTimeout(() => {
      if (token === generation.current)
        void observe(job.id, job.ownerNode, true);
    }, 1000);
    return () => window.clearTimeout(timer);
  }, [job, auto, busy]);

  function selectNode(owner: string) {
    generation.current++;
    setNode(owner);
    setJob(null);
    setPage(null);
    setRecoverId("");
    setListing(
      (previous) => previous && { ...previous, items: [], nextAfter: null },
    );
    void load(owner);
  }

  function abandon() {
    generation.current++;
    setPendingId(null);
  }

  async function submit() {
    if (!catalog || !node || busy || pendingId || refreshing || exporting)
      return;
    let projection;
    try {
      projection = wccProjection(
        catalog.version,
        vertices,
        isolatedOnly ? [] : edges,
        sourceVersion,
      );
    } catch (failure) {
      setError((failure as Error).message);
      return;
    }
    setError("");
    setBusy(true);
    generation.current++;
    const id = randomId();
    setPendingId(id);
    setRecoverId(id);
    setPage(null);
    setJob(null);
    try {
      const result = await api<AnalysisJobStatus>(path(id), projection, "PUT");
      if (!mounted.current) return;
      if (
        result.id !== id ||
        result.ownerNode !== node ||
        result.graph !== graph
      )
        throw new Error("提交收据与请求标识不一致");
      setJob(result);
      setPendingId(null);
      setAuto(true);
      void load();
    } catch (failure) {
      if (!mounted.current) return;
      // 仅对服务端明确拒绝的请求释放标识。网络中断、未知错误及不完整收据都必须按原ID核实。
      if (
        failure instanceof ApiError &&
        [
          "VERSION_CONFLICT",
          "GRAPH_NOT_FOUND",
          "INVALID_ANALYSIS_REQUEST",
          "INVALID_JSON",
          "BODY_TOO_LARGE",
          "ANALYSIS_LIMIT",
          "ANALYSIS_BUSY",
          "ANALYSIS_NOT_ACCEPTING",
        ].includes(failure.code)
      ) {
        setPendingId(null);
        setRecoverId("");
        setError(failure.message);
        if (failure.code === "VERSION_CONFLICT") await refreshCatalog();
      } else
        setError(
          `提交结果未确认，请先按原标识读取，勿重复创建：${(failure as Error).message}`,
        );
    } finally {
      if (mounted.current) setBusy(false);
    }
  }
  async function read(after: string | null = null) {
    if (!selectedPath || !job) return;
    const token = ++generation.current;
    try {
      const value = await api<AnalysisJobPage>(
        `${selectedPath}/results?limit=100${after ? "&after=" + encodeURIComponent(after) : ""}`,
      );
      if (!mounted.current || token !== generation.current) return;
      if (
        value.inputDigest !== job.inputDigest ||
        String(value.mappingVersion) !== String(job.projection.mappingVersion)
      )
        throw new Error("结果页与所选作业不一致");
      setPage(value);
      setError("");
    } catch (failure) {
      if (mounted.current && token === generation.current)
        setError((failure as Error).message);
    }
  }
  async function action(kind: "cancel" | "delete") {
    if (!selectedPath || !job || busy || exporting) return;
    if (
      kind === "delete" &&
      !window.confirm("删除该终态作业及结果？删除后不能用此标识恢复。")
    )
      return;
    generation.current++;
    setBusy(true);
    setError("");
    try {
      if (kind === "cancel") {
        const value = await api<AnalysisJobStatus>(
          selectedPath + "/cancel",
          {},
          "POST",
        );
        if (
          value.graph !== graph ||
          value.ownerNode !== job.ownerNode ||
          value.id !== job.id
        )
          throw new Error("取消响应与原作业不一致");
        setJob(value);
      } else {
        await api(selectedPath, undefined, "DELETE");
        setJob(null);
        setPage(null);
      }
      void load();
    } catch (failure) {
      setError((failure as Error).message);
    } finally {
      setBusy(false);
    }
  }
  async function download() {
    if (!job || !selectedPath || exporting) return;
    const controller = new AbortController();
    exportAbort.current = controller;
    const frozen = job,
      requestPath = selectedPath;
    let writer: FileWriter | null = null;
    setExporting(true);
    setExportRows(0);
    setError("");
    try {
      const picker = (window as SaveWindow).showSaveFilePicker?.bind(window);
      if (picker)
        writer = await (
          await picker({ suggestedName: `wcc-${job.id}.jsonl` })
        ).createWritable();
      else if (Number(String(job.resultBytes)) > 64 * 1024 * 1024)
        throw new Error(
          "此浏览器无法流式写文件；请用支持文件保存的浏览器或命令行逐页导出",
        );
      const chunks: BlobPart[] = [];
      let bytes = 0,
        rows = 0;
      await exportAnalysis(
        frozen,
        async (after) => {
          const result = await api<AnalysisJobPage>(
            `${requestPath}/results?limit=1000${after ? "&after=" + encodeURIComponent(after) : ""}`,
            undefined,
            "GET",
            { signal: controller.signal },
          );
          rows += result.rows.length;
          if (mounted.current) setExportRows(rows);
          return result;
        },
        async (text) => {
          if (writer) await writer.write(text);
          else {
            bytes += new TextEncoder().encode(text).length;
            if (bytes > 64 * 1024 * 1024)
              throw new Error(
                "此浏览器内存下载上限64MiB，请使用流式文件保存或命令行",
              );
            chunks.push(text);
          }
        },
        () => {
          if (controller.signal.aborted)
            throw new Error("已停止导出；后台作业结果仍保留");
        },
      );
      if (writer) await writer.close();
      else {
        const url = URL.createObjectURL(
          new Blob(chunks, { type: "application/x-ndjson" }),
        );
        const link = document.createElement("a");
        link.href = url;
        link.download = `wcc-${frozen.id}.jsonl`;
        link.click();
        window.setTimeout(() => URL.revokeObjectURL(url), 1000);
      }
    } catch (failure) {
      if (writer) await writer.abort().catch(() => {});
      if (mounted.current) setError((failure as Error).message);
    } finally {
      if (mounted.current) setExporting(false);
      exportAbort.current = null;
    }
  }
  const stopExport = () => exportAbort.current?.abort();
  return {
    catalog,
    listing,
    node,
    selectNode,
    vertices,
    setVertices,
    edges,
    setEdges,
    sourceVersion,
    setSourceVersion,
    job,
    page,
    pendingId,
    abandon,
    recoverId,
    setRecoverId,
    isolatedOnly,
    setIsolatedOnly,
    busy,
    error,
    exporting,
    exportRows,
    auto,
    setAuto,
    refreshing,
    refresh,
    load,
    observe,
    submit,
    action,
    read,
    download,
    stopExport,
  };
}
