import { pretty } from "../model/client";
import { analysisTerminalStates } from "../model/analysis-jobs.mjs";
import { useAnalysisJobs } from "../model/workflows/useAnalysisJobs";
import { ResultTable } from "../components/Results";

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
  const {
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
  } = useAnalysisJobs(graph);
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
          <fieldset disabled={refreshing || busy || !!pendingId || exporting}>
            <p>
              映射版本 {String(catalog?.version ?? "未加载")} ·
              明确选择顶点及关系范围
            </p>
            <label>
              执行节点
              <select
                aria-label="WCC执行节点"
                value={node}
                onChange={(event) => selectNode(event.target.value)}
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
                  abandon();
              }}
            >
              结束提交恢复
            </button>
          </p>
        )}
        <div className="actions">
          <input
            aria-label="恢复WCC作业标识"
            disabled={busy || !!pendingId}
            value={recoverId}
            onChange={(event) => setRecoverId(event.target.value)}
            placeholder="输入已提交的作业UUID"
          />
          <button
            disabled={busy || !recoverId || !node || exporting}
            onClick={() => void observe(recoverId)}
          >
            读取原作业
          </button>
          <button disabled={busy || exporting || !!pendingId} onClick={refresh}>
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
            disabled={
              busy || exporting || !!pendingId || value.ownerNode !== node
            }
            onClick={() => void observe(value.id, value.ownerNode)}
          >
            {names[value.state] ?? value.state} · {value.id} ·{" "}
            {value.submittedAt}
          </button>
        ))}
        {!listing?.items.length && (
          <p className="subtle">该节点当前没有保留作业</p>
        )}
        {listing?.nextAfter && (
          <button
            disabled={busy || exporting || !!pendingId}
            onClick={() => void load(node, listing.nextAfter!)}
          >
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
            <button onClick={() => void observe(job.id, job.ownerNode)}>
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
                <button
                  disabled={busy || exporting}
                  onClick={() => void read()}
                >
                  查看结果第一页
                </button>
                <button
                  disabled={busy || exporting}
                  onClick={() => void download()}
                >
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
              <button onClick={stopExport}>停止导出</button>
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
