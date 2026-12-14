// @ts-check
// 与 Playground 相同的有界编辑历史模式；只记录不可变模型快照，不混用发布版本。
/** @template T @param {T} value @returns {{past:T[],present:T,future:T[]}} */
export function initialHistory(value) {
  return { past: [], present: value, future: [] };
}
/** @template T @param {{past:T[],present:T,future:T[]}} history @param {T} value */
export function edit(history, value) {
  return {
    past: [...history.past, history.present].slice(-50),
    present: value,
    future: [],
  };
}
/** @template T @param {{past:T[],present:T,future:T[]}} history */
export function undo(history) {
  if (!history.past.length) return history;
  return {
    past: history.past.slice(0, -1),
    present: /** @type {T} */ (history.past.at(-1)),
    future: [history.present, ...history.future],
  };
}
/** @template T @param {{past:T[],present:T,future:T[]}} history */
export function redo(history) {
  if (!history.future.length) return history;
  return {
    past: [...history.past, history.present].slice(-50),
    present: history.future[0],
    future: history.future.slice(1),
  };
}
