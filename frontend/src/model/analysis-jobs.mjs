import { isLosslessNumber, stringify, compareNumber } from "lossless-json";

export const analysisTerminalStates = new Set([
  "SUCCEEDED",
  "FAILED",
  "CANCELLED",
  "INTERRUPTED",
  "EXPIRED",
]);
const states = new Set([
  "QUEUED",
  "LOADING",
  "COMPUTING",
  "WRITING",
  "CANCEL_REQUESTED",
  ...analysisTerminalStates,
]);
/** @typedef {import('./types').AnalysisJobStatus} Job */
/** @param {unknown} value @returns {value is Record<string,unknown>} */
const object = (value) =>
  !!value &&
  typeof value === "object" &&
  !Array.isArray(value) &&
  !isLosslessNumber(value);
/** @param {unknown} value */
const count = (value) =>
  ((typeof value === "number" && Number.isSafeInteger(value)) ||
    isLosslessNumber(value)) &&
  /^(0|[1-9][0-9]*)$/.test(String(value)) &&
  compareNumber(String(value), "9223372036854775807") <= 0;
/** @param {unknown} value */
const text = (value) => typeof value === "string" && value.length > 0;

/** 持久作业和一次HTTP响应分开判断，缺少关键终态证据时不能显示“已完成”。
 * @param {unknown} value */
export function assertAnalysisStatus(value) {
  if (
    !object(value) ||
    !text(value.id) ||
    !text(value.graph) ||
    !text(value.ownerNode) ||
    !text(value.ownerInstance) ||
    !states.has(String(value.state)) ||
    !object(value.projection) ||
    !count(value.projection.mappingVersion) ||
    String(value.projection.mappingVersion) === "0" ||
    !Array.isArray(value.projection.vertexLabels) ||
    !value.projection.vertexLabels.length ||
    !value.projection.vertexLabels.every(text) ||
    !Array.isArray(value.projection.relationshipTypes) ||
    !value.projection.relationshipTypes.every(text) ||
    !object(value.progress) ||
    ![
      value.progress.vertices,
      value.progress.edges,
      value.progress.sqlExecutions,
      value.progress.jdbcRows,
      value.progress.workBytes,
    ].every(count) ||
    !object(value.progress.stageMs) ||
    !Object.values(value.progress.stageMs).every(count) ||
    !text(value.submittedAt) ||
    !text(value.updatedAt) ||
    (value.expiresAt !== null && !text(value.expiresAt))
  )
    throw new Error("异步作业状态响应不完整，请按原标识读取");
  if (
    value.state === "SUCCEEDED" &&
    (!count(value.resultRows) ||
      !count(value.resultBytes) ||
      !count(value.components) ||
      value.consistency !== "MATERIALIZED_OBSERVATION" ||
      typeof value.inputDigest !== "string" ||
      !/^v1:[0-9a-f]{64}$/.test(value.inputDigest) ||
      typeof value.mappingDigest !== "string" ||
      !/^[0-9a-f]{64}$/.test(value.mappingDigest))
  )
    throw new Error("作业成功状态缺少完整输入和结果证据");
}

/** @param {unknown} value */
export function assertAnalysisListing(value) {
  if (
    !object(value) ||
    !text(value.ownerNode) ||
    !text(value.instanceId) ||
    !Array.isArray(value.availableNodes) ||
    !value.availableNodes.every(text) ||
    !Array.isArray(value.items) ||
    (value.nextAfter !== null && !text(value.nextAfter))
  )
    throw new Error("作业列表响应不合法");
  value.items.forEach(assertAnalysisStatus);
}

/** @param {unknown} value */
export function assertAnalysisPage(value) {
  if (
    !object(value) ||
    !Array.isArray(value.columns) ||
    value.columns.join("|") !== "elementId|componentId|componentSize" ||
    !Array.isArray(value.rows) ||
    !value.rows.every(
      (row) =>
        Array.isArray(row) &&
        row.length === 3 &&
        text(row[0]) &&
        text(row[1]) &&
        count(row[2]) &&
        String(row[2]) !== "0",
    ) ||
    !count(value.mappingVersion) ||
    typeof value.inputDigest !== "string" ||
    !/^v1:[0-9a-f]{64}$/.test(value.inputDigest) ||
    (value.nextAfter !== null && !text(value.nextAfter))
  )
    throw new Error("WCC结果页响应不合法");
}

/** @param {import('./types').Version} version @param {string[]} vertices @param {string[]} edges @param {string} sourceVersion */
export function wccProjection(version, vertices, edges, sourceVersion) {
  if (
    !/^[1-9][0-9]*$/.test(String(version)) ||
    !vertices.length ||
    vertices.length > 32 ||
    edges.length > 32 ||
    new Set(vertices).size !== vertices.length ||
    new Set(edges).size !== edges.length
  )
    throw new Error("请选择有效映射版本、1～32种顶点标签和最多32种关系类型");
  return {
    mappingVersion: version,
    vertexLabels: [...vertices],
    relationshipTypes: [...edges],
    ...(sourceVersion.trim() ? { sourceVersion: sourceVersion.trim() } : {}),
  };
}

/** 逐页写入JSONL；末尾完成标记及行数用于识别中断导出，不把部分下载冒充完整结果。
 * @param {Job} job
 * @param {(after:string|null)=>Promise<import('./types').AnalysisJobPage>} read
 * @param {(text:string)=>Promise<void>} write
 * @param {()=>void} check */
export async function exportAnalysis(job, read, write, check) {
  assertAnalysisStatus(job);
  if (job.state !== "SUCCEEDED") throw new Error("仅能导出成功作业");
  await write(stringify({ format: "org.ontograph.wcc.jsonl.v1", job }) + "\n");
  let after = null,
    rows = 0;
  const seen = new Set();
  do {
    check();
    const page = await read(after);
    assertAnalysisPage(page);
    if (
      page.inputDigest !== job.inputDigest ||
      String(page.mappingVersion) !== String(job.projection.mappingVersion)
    )
      throw new Error("结果页与原作业版本或摘要不一致");
    if (page.nextAfter && (!page.rows.length || seen.has(page.nextAfter)))
      throw new Error("结果页游标没有前进");
    for (const row of page.rows) {
      check();
      await write(stringify(row) + "\n");
      rows++;
    }
    after = page.nextAfter;
    if (after) seen.add(after);
  } while (after);
  if (String(rows) !== String(job.resultRows))
    throw new Error("WCC导出行数不完整");
  check();
  await write(
    stringify({ completed: true, rows, inputDigest: job.inputDigest }) + "\n",
  );
}
