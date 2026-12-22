// @ts-check
/** 服务端状态与页面的传输状态分开；UNKNOWN不是服务端终态。 */
export const terminalExecutionStates = new Set([
  "SUCCEEDED",
  "FAILED",
  "CANCELLED",
  "CANCEL_UNCONFIRMED",
  "EXPIRED",
]);
const states = new Set([
  "RESERVED",
  "RUNNING",
  "CANCEL_REQUESTED",
  ...terminalExecutionStates,
]);
const progression = new Map([
  ["RESERVED", 0],
  ["RUNNING", 1],
  ["CANCEL_REQUESTED", 2],
]);

/** 关键控制响应先检查结构，再参与状态归并；泛型声明不能替代运行时校验。
 * @param {unknown} value
 * @returns {import('./types').ExecutionStatus}
 */
export function assertExecutionStatus(value) {
  if (value === null || typeof value !== "object" || Array.isArray(value))
    throw new Error("执行响应必须为对象");
  const record = /** @type {Record<string,unknown>} */ (value);
  for (const key of ["instanceId", "id", "graph", "path", "createdAt"])
    if (typeof record[key] !== "string" || !record[key])
      throw new Error(`执行响应缺少合法的${key}`);
  if (typeof record.state !== "string" || !states.has(record.state))
    throw new Error("服务端执行状态不合法");
  for (const key of ["startedAt", "finishedAt", "errorCode"])
    if (record[key] !== null && typeof record[key] !== "string")
      throw new Error(`执行响应的${key}必须为字符串或null`);
  return /** @type {import('./types').ExecutionStatus} */ (value);
}

/**
 * 同一执行的终态证据优先于请求顺序；迟到的旧读取不能撤销已确认的停止。
 * @template {{state:string}} T
 * @param {T | undefined} previous
 * @param {T} incoming
 * @param {number} sequence
 * @param {number} appliedSequence
 * @returns {T}
 */
export function mergeExecutionObservation(
  previous,
  incoming,
  sequence,
  appliedSequence,
) {
  if (!states.has(incoming.state)) throw new Error("服务端执行状态不合法");
  if (previous && terminalExecutionStates.has(previous.state)) {
    if (
      terminalExecutionStates.has(incoming.state) &&
      incoming.state !== previous.state
    )
      throw new Error("同一执行返回了互相冲突的终态，保留原终态证据");
    return previous;
  }
  if (!terminalExecutionStates.has(incoming.state)) {
    if (previous && sequence < appliedSequence) return previous;
    if (
      previous &&
      (progression.get(incoming.state) ?? 0) <
        (progression.get(previous.state) ?? 0)
    )
      return previous;
  }
  return incoming;
}
