import { useEffect, useRef, useState } from "react";
import { api, pretty, CONTROL_TIMEOUT_MS } from "../model/client";
import { randomId } from "../model/ids.mjs";
import {
  analysisTerminalStates,
  exportAnalysis,
  wccProjection,
} from "../model/analysis-jobs.mjs";
import type {
  AnalysisJobListing,
  AnalysisJobPage,
  AnalysisJobStatus,
  Published,
} from "../model/types";
import { ResultTable } from "../components/Results";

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
const names: Record<string, string> = {
  QUEUED: "排队",
  LOADING: "加载输入",
  COMPUTING: "计算分量",
  WRITING: "保存结果",
  CANCEL_REQUESTED: "等待停止确认",
  SUCCEEDED: "成功",
  CANCELLED: "已取消",
  FAILED: "失败",
  INTERRUPTED: "进程中断",
  EXPIRED: "已到期",
};

/** 全图分析有独立作业页面，提交后保留ID；轮询仅观察，不自动重放提交。 */
export function AnalysisPage({ graph }: { graph: string }) {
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
  const listingGeneration = useRef(0);
  const generation = useRef(0),
    mounted = useRef(true),
    exportAbort = useRef<AbortController | null>(null);
  const path = (id: string, owner = node) =>
    `${base}/${encodeURIComponent(owner)}/${encodeURIComponent(id)}`;
  const selectedPath = job ? path(job.id, job.ownerNode) : null;
  useEffect(() => {
    mounted.current = true;
    void load();
    void api<Published>(`/graphs/${encodeURIComponent(graph)}/schema`)
      .then((value) => {
        if (mounted.current) setCatalog(value);
      })
      .catch((failure) => {
        if (mounted.current) setError((failure as Error).message);
      });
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
      setListing(result);
      setNode(result.ownerNode);
    } catch (failure) {
      if (mounted.current) setError((failure as Error).message);
    }
  }
  async function observe(id: string, owner = node) {
    const token = ++generation.current;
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
    setPendingId(null);
    setRecoverId(id);
    setPage(null);
    setError("");
  }
  useEffect(() => {
    if (!job || !auto || analysisTerminalStates.has(job.state)) return;
    const timer = window.setTimeout(() => {
      void observe(job.id, job.ownerNode).catch((failure) => {
        if (mounted.current) {
          setAuto(false);
          setError((failure as Error).message);
        }
      });
    }, 1000);
    return () => window.clearTimeout(timer);
  }, [job, auto]);
  async function submit() {
    if (!catalog || !node || busy || pendingId) return;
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
      if (mounted.current)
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
      if (mounted.current) setError((failure as Error).message);
    }
  }
  async function action(kind: "cancel" | "delete") {
    if (!selectedPath || !job || busy || exporting) return;
    if (
      kind === "delete" &&
      !window.confirm("删除该终态作业及结果？删除后不能用此标识恢复。")
    )
      return;
    setBusy(true);
    setError("");
    try {
      if (kind === "cancel")
        setJob(
          await api<AnalysisJobStatus>(selectedPath + "/cancel", {}, "POST"),
        );
      else {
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
  const toggle = (values: string[], value: string) =>
    values.includes(value)
      ? values.filter((item) => item !== value)
      : [...values, value];
  return (
    <div className="analysis-page">
      <section className="panel">
        <h2>WCC弱连通分量</h2>
        <p>
          忽略边方向，找出所选范围内互相连接的节点组，包含孤立点。后台作业独立执行，不修改源数据。
        </p>
        <details>
          <summary>新建分析作业</summary>
          <fieldset disabled={busy || !!pendingId || exporting}>
            <p>
              映射版本 {String(catalog?.version ?? "未加载")} ·
              明确选择顶点及关系范围
            </p>
            <label>
              执行节点
              <select
                aria-label="WCC执行节点"
                value={node}
                onChange={(event) => {
                  setNode(event.target.value);
                  void load(event.target.value);
                }}
              >
                {(listing?.availableNodes ?? []).map((value) => (
                  <option key={value}>{value}</option>
                ))}
              </select>
            </label>
            <p>顶点标签</p>
            <div className="actions">
              {Object.keys(catalog?.schema.vertices ?? {}).map((label) => (
                <label key={label}>
                  <input
                    type="checkbox"
                    aria-label={`WCC顶点 ${label}`}
                    checked={vertices.includes(label)}
                    onChange={() =>
                      setVertices((values) => toggle(values, label))
                    }
                  />
                  {label}
                </label>
              ))}
            </div>
            <label>
              <input
                type="checkbox"
                aria-label="WCC不使用关系"
                checked={isolatedOnly}
                onChange={(event) => setIsolatedOnly(event.target.checked)}
              />
              不使用关系（每个所选点独立成分量）
            </label>
            <p>关系类型</p>
            <div className="actions">
              {Object.keys(catalog?.schema.edges ?? {}).map((label) => (
                <label key={label}>
                  <input
                    type="checkbox"
                    aria-label={`WCC关系 ${label}`}
                    disabled={isolatedOnly}
                    checked={edges.includes(label)}
                    onChange={() => setEdges((values) => toggle(values, label))}
                  />
                  {label}
                </label>
              ))}
            </div>
            <label>
              源版本说明（可选，不代表快照已验证）
              <input
                aria-label="WCC源版本说明"
                maxLength={256}
                value={sourceVersion}
                onChange={(event) => setSourceVersion(event.target.value)}
              />
            </label>
            <button
              disabled={
                !catalog ||
                !node ||
                !vertices.length ||
                (!isolatedOnly && !edges.length)
              }
              onClick={() => void submit()}
            >
              提交WCC作业
            </button>
          </fieldset>
        </details>
        {pendingId && (
          <p role="status">
            待确认提交 {pendingId}。先读取原标识；页面不会自动重新提交。
            <button
              disabled={busy}
              onClick={() => {
                if (
                  window.confirm(
                    "结束当前提交恢复？这不会停止可能已提交的作业，请保留原标识。",
                  )
                )
                  setPendingId(null);
              }}
            >
              结束提交恢复
            </button>
          </p>
        )}
        <div className="actions">
          <input
            aria-label="恢复WCC作业标识"
            value={recoverId}
            onChange={(event) => setRecoverId(event.target.value)}
            placeholder="输入已提交的作业UUID"
          />
          <button
            disabled={!recoverId || !node || exporting}
            onClick={() =>
              void observe(recoverId).catch((failure) =>
                setError((failure as Error).message),
              )
            }
          >
            读取原作业
          </button>
          <button disabled={exporting} onClick={() => void load()}>
            刷新作业列表
          </button>
        </div>
        {error && (
          <p className="error" role="alert">
            {error}
          </p>
        )}
      </section>
      <section className="panel" aria-label="WCC作业列表">
        <h2>已保留作业</h2>
        {listing?.items.map((value) => (
          <button
            key={value.id}
            disabled={exporting}
            onClick={() =>
              void observe(value.id, value.ownerNode).catch((failure) =>
                setError((failure as Error).message),
              )
            }
          >
            {names[value.state] ?? value.state} · {value.id} ·{" "}
            {value.submittedAt}
          </button>
        ))}
        {!listing?.items.length && (
          <p className="subtle">该节点当前没有保留作业</p>
        )}
        {listing?.nextAfter && (
          <button onClick={() => void load(node, listing.nextAfter!)}>
            下一页作业
          </button>
        )}
      </section>
      {job && (
        <section className="panel" aria-label="WCC作业详情">
          <h2>{names[job.state] ?? job.state}</h2>
          <p>
            {job.ownerNode} · {job.id} · 输入映射版本{" "}
            {String(job.projection.mappingVersion)}
          </p>
          <p>
            已加载 {String(job.progress.vertices)} 点 /{" "}
            {String(job.progress.edges)} 边
          </p>
          {job.failure && (
            <p className="error">
              {job.failure.code}
              {job.failure.constraint
                ? ` · ${job.failure.constraint}：限制${String(job.failure.maximum)}，观察${String(job.failure.observed)}`
                : ""}
            </p>
          )}
          {!analysisTerminalStates.has(job.state) && (
            <label>
              <input
                type="checkbox"
                checked={auto}
                onChange={(event) => setAuto(event.target.checked)}
              />
              自动读取进度
            </label>
          )}
          <div className="actions">
            <button
              onClick={() =>
                void observe(job.id, job.ownerNode).catch((failure) =>
                  setError((failure as Error).message),
                )
              }
            >
              刷新作业状态
            </button>
            {!analysisTerminalStates.has(job.state) && (
              <button disabled={busy} onClick={() => void action("cancel")}>
                请求停止作业
              </button>
            )}
            {analysisTerminalStates.has(job.state) && (
              <button
                disabled={busy || exporting}
                onClick={() => void action("delete")}
              >
                删除作业及结果
              </button>
            )}
          </div>
          {job.state === "SUCCEEDED" && (
            <>
              <p>
                完整结果 {String(job.resultRows)} 个节点 ·{" "}
                {String(job.components)} 个弱连通分量
              </p>
              <p className="subtle">
                多SQL物化观察，不代表Doris时点快照；componentId是本次分量代表，不是长期业务身份。
              </p>
              <div className="actions">
                <button disabled={exporting} onClick={() => void read()}>
                  查看结果第一页
                </button>
                <button disabled={exporting} onClick={() => void download()}>
                  导出完整WCC结果 JSONL
                </button>
              </div>
              <details>
                <summary>输入与结果依据</summary>
                <pre className="json-view">
                  {pretty({
                    projection: job.projection,
                    inputDigest: job.inputDigest,
                    mappingDigest: job.mappingDigest,
                    consistency: job.consistency,
                    progress: job.progress,
                    expiresAt: job.expiresAt,
                  })}
                </pre>
              </details>
            </>
          )}
          {exporting && (
            <p role="status">
              已读取{exportRows}行用于导出{" "}
              <button onClick={() => exportAbort.current?.abort()}>
                停止导出
              </button>
            </p>
          )}
          {page && (
            <div aria-label="WCC结果页">
              <ResultTable result={page} />
              {page.nextAfter && (
                <button onClick={() => void read(page.nextAfter)}>
                  下一页结果
                </button>
              )}
            </div>
          )}
        </section>
      )}
    </div>
  );
}
