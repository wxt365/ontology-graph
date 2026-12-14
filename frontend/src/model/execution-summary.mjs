import { compareNumber, isLosslessNumber } from "lossless-json";
import { assertExecutionStatus } from "./execution-state.mjs";

/** @typedef {(value: unknown) => boolean} Check */
/** @param {unknown} value @returns {value is Record<string, unknown>} */
const object = (value) =>
  value !== null &&
  typeof value === "object" &&
  !Array.isArray(value) &&
  !isLosslessNumber(value);
/** @type {Check} */
const text = (value) => typeof value === "string";
/** @type {Check} */
const bool = (value) => typeof value === "boolean";
/** 保留Long精度，不接受已经丢失精度的原生number。 @type {Check} */
const count = (value) =>
  ((typeof value === "number" && Number.isSafeInteger(value)) ||
    isLosslessNumber(value)) &&
  /^\d+$/.test(String(value)) &&
  compareNumber(String(value), "9223372036854775807") <= 0;
/** @type {Check} */
const int = (value) =>
  count(value) && compareNumber(String(value), "2147483647") <= 0;
/** @param {Check} check @returns {Check} */
const nullable = (check) => (value) => value === null || check(value);
/** @param {Record<string, Check>} fields @returns {Check} */
const shape = (fields) => (value) =>
  object(value) &&
  Object.entries(fields).every(([key, check]) => check(value[key]));
/** @type {Check} */
const counters = (value) => object(value) && Object.values(value).every(count);
const layer = shape({
  sequence: count,
  segment: int,
  depth: int,
  inputVertices: count,
  recordKind: text,
  adjacencyBatches: count,
  adjacencyRecords: count,
  completed: bool,
  targetFound: bool,
});
const failure = shape({
  code: text,
  stage: text,
  layer: nullable(count),
  limit: nullable(
    shape({ constraint: text, maximum: count, observed: nullable(count) }),
  ),
});
const query = shape({
  schemaVersion: count,
  mode: text,
  reason: text,
  outcome: text,
  stage: text,
  elapsedMs: count,
  stageMs: counters,
  backfillMs: nullable(count),
  sqlAttempts: count,
  sqlExecutions: count,
  jdbcRows: count,
  work: counters,
  omittedLayers: count,
  layers: (value) => Array.isArray(value) && value.every(layer),
  failure: nullable(failure),
  returnedRows: nullable(count),
  resultTruncated: nullable(bool),
  dorisScannedRows: nullable(count),
  profiledStatements: int,
  profileStatus: text,
});

/** 摘要是执行证据，缺字段必须拒绝，不能用空集合或0补齐。
 * @param {unknown} value @returns {import('./types').ExecutionSummaryData} */
export function assertExecutionSummary(value) {
  if (!object(value)) throw new Error("执行摘要必须为对象");
  assertExecutionStatus(value.execution);
  if (!nullable(query)(value.query))
    throw new Error("执行摘要字段不符合接口合同");
  return /** @type {import('./types').ExecutionSummaryData} */ (value);
}

/** @param {import('./types').ExecutionSummaryData} summary
 * @param {{id:string, graph:string, path:string, instanceId?:string}} expected */
export function assertSummaryIdentity(summary, expected) {
  if (
    ["id", "graph", "path", "instanceId"].some(
      (key) =>
        summary.execution[
          /** @type {'id'|'graph'|'path'|'instanceId'} */ (key)
        ] !== expected[/** @type {'id'|'graph'|'path'|'instanceId'} */ (key)],
    )
  )
    throw new Error("摘要与原执行的身份、图、路径或服务实例不一致");
}
