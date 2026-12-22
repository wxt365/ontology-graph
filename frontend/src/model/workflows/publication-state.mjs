// @ts-check
/** @typedef {import('../types').PublicationAttempt} Attempt */
/** @typedef {import('../types').PublicationReview} Review */
/** @typedef {{attempt: Attempt|null, review: Review|null, refresh: number}} State */
/** @typedef {(
 * {type:'track'|'observed', attempt:Attempt} |
 * {type:'prepared', intent:import('../types').PublicationIntent} |
 * {type:'reviewed', review:Review} |
 * {type:'failed', rejected:boolean, fallback?:Attempt} |
 * {type:'clearReview'|'endRecovery'|'refresh'}
 * )} Event
 */
/** @returns {State} */
export function initialPublicationState() {
  return { attempt: null, review: null, refresh: 0 };
}

/** 发布事件集中归并；提交之后读取模型或同步草稿失败，不撤销提交证据。
 * @param {State} state
 * @param {Event} event
 * @returns {State}
 */
export function publicationTransition(state, event) {
  switch (event.type) {
    case "track":
    case "observed":
      return {
        ...state,
        attempt: event.attempt,
        review: event.attempt.status === "COMMITTED" ? null : state.review,
      };
    case "prepared":
      return { ...state, attempt: { ...event.intent, status: "PREPARED" } };
    case "reviewed":
      return {
        ...state,
        review: event.review,
        attempt:
          !event.review.report.canCommit && state.attempt
            ? { ...state.attempt, status: "REJECTED" }
            : state.attempt,
      };
    case "failed": {
      if (state.attempt?.status === "COMMITTED") return state;
      // 恢复准备成功后，后续审查失败也要保留新取得的冻结模型标识。
      const attempt = state.attempt ?? event.fallback;
      return {
        ...state,
        attempt: attempt
          ? { ...attempt, status: event.rejected ? "REJECTED" : "UNKNOWN" }
          : null,
      };
    }
    case "clearReview":
      return { ...state, review: null };
    case "endRecovery":
      return { ...state, attempt: null, review: null };
    case "refresh":
      return { ...state, refresh: state.refresh + 1 };
  }
}
